package io.github.qhung13.asep.codedelivery;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.Properties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.authorization.AuthorizationDecision;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.client.RestTemplate;

@Configuration(proxyBeanMethods = false)
class WorkflowDashboardConfiguration {
    @Bean
    @Order(2)
    SecurityFilterChain baselineHttp(HttpSecurity http) {
        // Existing application traffic keeps its current exposure. The new
        // route fails closed even when dashboard wiring is absent.
        return http.authorizeHttpRequests(rules -> rules.requestMatchers("/api/vnext/workflows/**").denyAll()
                .anyRequest().permitAll()).build();
    }

    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(name = "asep.workflow-dashboard.enabled", havingValue = "true")
    @EnableConfigurationProperties(WorkflowDashboardSettings.class)
    static class Enabled {
        @Bean
        @Order(1)
        SecurityFilterChain workflowHttp(HttpSecurity http, WorkflowDashboardSettings settings,
                                        JwtDecoder decoder) {
            return http.securityMatcher("/api/vnext/workflows/**")
                    .sessionManagement(sessions -> sessions.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                    .authorizeHttpRequests(rules -> rules.requestMatchers(HttpMethod.GET, "/api/vnext/workflows/*")
                            .access((auth, request) -> new AuthorizationDecision(
                                    auth.get().getPrincipal() instanceof Jwt jwt && settings.owner(jwt)))
                            .anyRequest().denyAll())
                    .oauth2ResourceServer(oauth -> oauth.jwt(jwt -> jwt.decoder(decoder))).build();
        }

        @Bean
        JwtDecoder workflowJwt(WorkflowDashboardSettings settings) {
            var requestFactory = new JdkClientHttpRequestFactory(java.net.http.HttpClient.newBuilder()
                    .connectTimeout(Duration.ofSeconds(3)).followRedirects(java.net.http.HttpClient.Redirect.NEVER).build());
            requestFactory.setReadTimeout(Duration.ofSeconds(3));
            var decoder = NimbusJwtDecoder.withJwkSetUri(settings.jwks().toString())
                    .restOperations(new RestTemplate(requestFactory)).build();
            validate(decoder, settings);
            return decoder;
        }

        static void validate(NimbusJwtDecoder decoder, WorkflowDashboardSettings settings) {
            decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
                    JwtValidators.createDefaultWithIssuer(settings.issuer().toString()),
                    token -> token.getExpiresAt() != null && token.getExpiresAt().isAfter(Instant.now())
                            && token.getAudience() != null
                            && token.getAudience().contains(settings.audience())
                            ? OAuth2TokenValidatorResult.success()
                            : OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token"))));
        }

        @Bean(destroyMethod = "close")
        DeliveryHttpTransport workflowGitLab(WorkflowDashboardSettings settings) {
            // The only GitLab credential visible to this process is the dedicated reader.
            return DeliveryHttpTransport.dashboardReader(URI.create("https://gitlab.com"), Duration.ofSeconds(3),
                    path -> Map.of("PRIVATE-TOKEN", secret(settings.gitlabReadFile())));
        }

        @Bean
        WorkflowDashboard.Ledger workflowLedger(WorkflowDashboardSettings settings) {
            return new JdbcWorkflowDashboard(() -> {
                Properties properties = new Properties();
                properties.setProperty("user", "asep_delivery_observer");
                properties.setProperty("password", secret(settings.databasePasswordFile()));
                properties.setProperty("sslmode", "verify-full");
                properties.setProperty("sslrootcert", settings.databaseCaFile().toString());
                properties.setProperty("connectTimeout", "3");
                properties.setProperty("socketTimeout", "3");
                return DriverManager.getConnection(settings.databaseUrl(), properties);
            });
        }

        @Bean
        WorkflowDashboard workflowDashboard(WorkflowDashboard.Ledger ledger, DeliveryHttpTransport workflowGitLab) {
            return new WorkflowDashboard(ledger, new WorkflowDashboardGitLab(workflowGitLab, Clock.systemUTC()));
        }

        private static String secret(Path path) {
            byte[] bytes = null;
            try {
                long uid = (int) Files.getAttribute(Path.of("/proc/self"), "unix:uid");
                ProtectedOperatorFiles.hierarchy(path.getParent(), uid);
                bytes = ProtectedOperatorFiles.read(path.getParent(), path, uid, 4096, true);
                int length = bytes.length;
                if (length > 0 && bytes[length - 1] == '\n') length--;
                if (length == 0) throw ProtectedOperatorFiles.denied();
                for (int index = 0; index < length; index++) {
                    if (bytes[index] < 33 || bytes[index] > 126) throw ProtectedOperatorFiles.denied();
                }
                return new String(bytes, 0, length, StandardCharsets.US_ASCII);
            } catch (java.io.IOException invalid) {
                throw ProtectedOperatorFiles.denied();
            } finally {
                if (bytes != null) Arrays.fill(bytes, (byte) 0);
            }
        }
    }
}
