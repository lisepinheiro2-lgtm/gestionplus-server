package fr.gestionplus.server.support;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import fr.gestionplus.server.GestionplusServerApplication;
import fr.gestionplus.server.account.ActivationCodeGenerator;
import fr.gestionplus.server.account.SmsIdentityChallenge.Purpose;
import fr.gestionplus.server.account.SmsMessageSender;
import fr.gestionplus.server.account.SuccessionOfferStore;
import fr.gestionplus.server.account.SuccessionRevisionStore;
import fr.gestionplus.server.account.SuccessionScope;
import fr.gestionplus.server.account.SuccessionSecurity;
import fr.gestionplus.server.account.SuccessionTransaction;
import fr.gestionplus.server.account.SuccessionTransfer;
import fr.gestionplus.server.auth.CompromisedPasswordChecker;
import fr.gestionplus.server.auth.RequestRateLimitExceededException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

public final class IsolatedClusterApplication {

	public static final String VOLUNTARY_SMS_CODE = "012345";

	private IsolatedClusterApplication() {
	}

	public static void main(String[] args) throws Exception {
		Properties properties = new Properties();

		try (var reader = Files.newBufferedReader(Path.of(args[0]), StandardCharsets.UTF_8)) {
			properties.load(reader);
		}

		String[] arguments = properties.stringPropertyNames().stream()
				.map(name -> "--" + name + "=" + properties.getProperty(name)).toArray(String[]::new);
		var context = new SpringApplicationBuilder(GestionplusServerApplication.class, ClusterTestConfiguration.class)
				.run(arguments);
		int port = ((WebServerApplicationContext) context).getWebServer().getPort();
		Path ready = Path.of(properties.getProperty("cluster.test.control-directory"),
				properties.getProperty("cluster.test.node") + "-ready.txt");
		Files.writeString(ready, Integer.toString(port), StandardCharsets.UTF_8);
	}

	@TestConfiguration(proxyBeanMethods = false)
	public static class ClusterTestConfiguration {

		@Bean
		SmsMessageSender isolatedMessageSender() {
			return (purpose, phone, code) -> {

				if (purpose != Purpose.MFA_ENROLLMENT) {
					throw new IllegalStateException("Les envois d’activation sont interdits dans cette validation.");
				}

			};
		}

		@Bean
		@Primary
		ActivationCodeGenerator isolatedCodeGenerator() {
			return new ActivationCodeGenerator() {
				@Override
				public String generate() {
					return VOLUNTARY_SMS_CODE;
				}
			};
		}

		@Bean
		@Primary
		CompromisedPasswordChecker isolatedPasswordChecker() {
			return password -> false;
		}

		@Bean
		WebMvcConfigurer delayedRead(@Value("${cluster.test.control-directory}") String directory,
				@Value("${cluster.test.node}") String node,
				SuccessionTransaction transaction, SuccessionScope scope, SuccessionTransfer transfer,
				SuccessionOfferStore offers, SuccessionRevisionStore revisions, SuccessionSecurity security) {
			return new WebMvcConfigurer() {
				@Override
				public void addInterceptors(InterceptorRegistry registry) {
					registry.addInterceptor(new HandlerInterceptor() {
						@Override
						public boolean preHandle(HttpServletRequest request, HttpServletResponse response,
								Object handler)
								throws Exception {

							if ("true".equals(request.getHeader("X-Cluster-Test-Succession-Quota"))) {

								try {
									security.beginSubmission();
									response.setStatus(204);
								} catch (RequestRateLimitExceededException limited) {
									response.setHeader("Retry-After", Long.toString(limited.retryAfterSeconds()));
									response.setStatus(429);
								}

								return false;
							}

							String offerID = request.getHeader("X-Cluster-Test-Finalize-Offer");

							if (offerID != null) {
								UUID target = UUID.fromString(offerID);
								Path root = Path.of(directory);
								Files.writeString(root.resolve("succession-" + target + "-" + node + ".marker"),
										"ready");
								String other = "first".equals(node) ? "second" : "first";
								Path otherMarker = root.resolve("succession-" + target + "-" + other + ".marker");
								long deadline = System.nanoTime() + Duration.ofSeconds(12).toNanos();

								while (!Files.exists(otherMarker)) {

									if (System.nanoTime() >= deadline) {
										response.setStatus(503);
										return false;
									}

									Thread.sleep(20);
								}

								try {
									transaction.execute(() -> {
										var offer = offers.findById(target).orElseThrow();
										var locked = scope.lock(offer.tenantID(), offer.outgoingUserID(),
												offer.successorUserID());
										return transfer.transferConfirmed(locked, target,
												revisions.find(target, 1).orElseThrow());
									});
									response.setStatus(204);
								} catch (AccessDeniedException denied) {
									response.setStatus(403);
								}

								return false;
							}

							if (!"true".equals(request.getHeader("X-Cluster-Test-Delay"))) {
								return true;
							}

							Path root = Path.of(directory);
							Files.writeString(root.resolve("read-blocked.marker"), "blocked");
							long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();

							while (!Files.exists(root.resolve("release-read.marker"))) {

								if (System.nanoTime() >= deadline) {
									response.setStatus(503);
									return false;
								}

								Thread.sleep(20);
							}

							return true;
						}
					}).addPathPatterns("/api/auth/me");
				}
			};
		}
	}
}
