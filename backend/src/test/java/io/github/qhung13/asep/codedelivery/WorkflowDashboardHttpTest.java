package io.github.qhung13.asep.codedelivery;

import com.nimbusds.jose.JOSEObjectType;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "asep.workflow-dashboard.enabled=true",
        "asep.workflow-dashboard.run-id=824b85cf-771a-4314-a979-abf028f43eb6",
        "asep.workflow-dashboard.operation-id=253b2116-0f30-41c8-a6bd-a72aa5902555",
        "asep.workflow-dashboard.owner-subject=fixture-owner",
        "asep.workflow-dashboard.audience=asep-observation",
        "asep.workflow-dashboard.issuer=https://issuer.invalid/realms/fixture",
        "asep.workflow-dashboard.jwks=https://issuer.invalid/realms/fixture/jwks",
        "asep.workflow-dashboard.gitlab-read-file=/nonexistent/fixture-gitlab",
        "asep.workflow-dashboard.database-password-file=/nonexistent/fixture-password",
        "asep.workflow-dashboard.database-ca-file=/nonexistent/fixture-ca",
        "asep.workflow-dashboard.database-url=jdbc:postgresql://127.0.0.1:65534/fixture"
})
class WorkflowDashboardHttpTest {
    private static final String RUN = "824b85cf-771a-4314-a979-abf028f43eb6";
    private static final String OP = "253b2116-0f30-41c8-a6bd-a72aa5902555";
    private static final String SHA = "a".repeat(40);
    private static final String ISSUER = "https://issuer.invalid/realms/fixture";
    private static final String AUDIENCE = "asep-observation";
    private static final KeyPair KEY = newKey();
    private static final HttpClient CLIENT = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();
    private static final AtomicInteger GITLAB_GETS = new AtomicInteger();
    private static final AtomicInteger LEDGER_READS = new AtomicInteger();
    private static final AtomicReference<String> FIXTURE = new AtomicReference<>("pending");
    private static final AtomicReference<DeliveryRecord.State> MR_STATE = new AtomicReference<>(DeliveryRecord.State.CONFIRMED);
    private static final HttpServer GITLAB = gitlabFixture();

    @LocalServerPort int backendPort;
    @Autowired WorkflowDashboardSettings settings;

    @Test void authenticatedOwnerOnlyAndScopeCheckedBeforeLedgerOrRemote() throws Exception {
        int calls = LEDGER_READS.get();
        assertEquals(401, api(null, RUN).statusCode());
        assertEquals(401, api(token("fixture-owner", "owner", "another-client", ISSUER, KEY), RUN).statusCode());
        assertEquals(401, api(token("fixture-owner", "owner", AUDIENCE, "https://other.invalid", KEY), RUN).statusCode());
        assertEquals(401, api(token("fixture-owner", "owner", AUDIENCE, ISSUER, newKey()), RUN).statusCode());
        assertEquals(403, api(token("fixture-owner", "viewer", AUDIENCE, ISSUER, KEY), RUN).statusCode());
        assertEquals(403, api(token("other-owner", "owner", AUDIENCE, ISSUER, KEY), RUN).statusCode());
        assertEquals(404, api(owner(), UUID.randomUUID().toString()).statusCode());
        assertEquals(calls, LEDGER_READS.get());
        assertEquals(200, api(owner(), RUN).statusCode());
    }

    @Test void backendSeparatesExactPipelineAndMergeFromDurableDraft() throws Exception {
        var cases = Map.ofEntries(Map.entry("pending", "PENDING"), Map.entry("failed", "FAILED"),
                Map.entry("success", "PASSED"), Map.entry("empty", "NO_PIPELINE"), Map.entry("other-sha", "NOT_VERIFIED"),
                Map.entry("missing", "NOT_VERIFIED"), Map.entry("malformed-id", "NOT_VERIFIED"),
                Map.entry("next-page", "NOT_VERIFIED"), Map.entry("merged", "PASSED"),
                Map.entry("branch-then-mr", "PENDING"), Map.entry("link-next", "NOT_VERIFIED"),
                Map.entry("missing-pagination", "NOT_VERIFIED"));
        for (var entry : cases.entrySet()) {
            FIXTURE.set(entry.getKey());
            var response = api(owner(), RUN);
            assertEquals(200, response.statusCode());
            assertTrue(response.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
            var json = JdbcDeliveryLedger.JSON.readTree(response.body());
            assertEquals("CONFIRMED", json.at("/delivery/branchPush").asString());
            assertEquals("CONFIRMED", json.at("/delivery/draftMr").asString());
            assertEquals(entry.getKey().equals("merged") ? "MERGED" : "NOT_MERGED", json.path("humanMerge").asString());
            assertEquals(entry.getValue(), json.at("/ci/status").asString(), entry.getKey());
            if (entry.getValue().equals("NOT_VERIFIED")) {
                assertTrue(json.at("/ci/observedAt").isNull());
                assertTrue(json.at("/ci/pipelineId").isNull());
            } else {
                assertEquals(SHA, json.at("/ci/candidateSha").asString());
                assertNotNull(Instant.parse(json.at("/ci/observedAt").asString()));
                if (entry.getValue().equals("NO_PIPELINE")) assertTrue(json.at("/ci/pipelineId").isNull());
                else assertEquals("42", json.at("/ci/pipelineId").asString());
            }
        }
    }

    @Test void uncertainDraftDoesNotQueryGitLab() throws Exception {
        int calls = GITLAB_GETS.get();
        MR_STATE.set(DeliveryRecord.State.UNKNOWN);
        try {
            var json = JdbcDeliveryLedger.JSON.readTree(api(owner(), RUN).body());
            assertEquals("UNKNOWN", json.at("/delivery/draftMr").asString());
            assertEquals("NOT_VERIFIED", json.at("/ci/status").asString());
            assertEquals(calls, GITLAB_GETS.get());
        } finally {
            MR_STATE.set(DeliveryRecord.State.CONFIRMED);
        }
    }

    @Test void packagedNextDashboardRendersRealAuthenticatedBackendResponses() throws Exception {
        String frontend = System.getenv("ASEP_WORKFLOW_DASHBOARD_FRONTEND");
        assumeTrue(frontend != null, "Set the path to a built Next app to run the HTTP-to-UI fixture");
        Path root = Path.of(frontend);
        assertTrue(Files.isRegularFile(root.resolve(".next/BUILD_ID")), "Build Next before running the fixture");
        int port;
        try (var bound = new ServerSocket(0)) { port = bound.getLocalPort(); }
        var log = Files.createTempFile("asep-workflow-next-", ".log");
        var builder = new ProcessBuilder("node", "node_modules/next/dist/bin/next", "start",
                "--hostname", "127.0.0.1", "--port", Integer.toString(port))
                .directory(root.toFile()).redirectErrorStream(true).redirectOutput(log.toFile());
        builder.environment().put("ASEP_WORKFLOW_BACKEND_ORIGIN", "http://127.0.0.1:" + backendPort);
        builder.environment().put("NEXT_TELEMETRY_DISABLED", "1");
        Process next = builder.start();
        try {
            URI page = URI.create("http://127.0.0.1:" + port + "/workflows/" + RUN);
            waitForNext(next, log, page.resolve("/"));
            for (var entry : Map.of("pending","Pending","failed","Failed","success","Passed",
                    "empty","No pipeline","other-sha","Not verified","missing","Not verified").entrySet()) {
                FIXTURE.set(entry.getKey());
                var rendered = http(page, owner());
                assertEquals(200, rendered.statusCode());
                String html = rendered.body();
                assertTrue(html.contains("<h2>CI</h2><p>" + entry.getValue() + "</p>"), entry.getKey());
                assertTrue(html.contains("<h2>Draft merge request</h2><p>Confirmed</p>"));
                assertTrue(html.contains("<h2>Human merge</h2><p>Not merged</p>"));
                assertTrue(html.contains(SHA));
                assertFalse(html.contains("Bearer "));
                assertEquals(!entry.getValue().equals("Not verified"), html.contains("<time dateTime="));
                assertEquals(!entry.getValue().equals("Not verified") && !entry.getKey().equals("empty"),
                        html.contains("Pipeline #"));
            }
            String viewer = http(page, token("fixture-owner", "viewer", AUDIENCE, ISSUER, KEY)).body();
            assertTrue(viewer.contains("Workflow unavailable"));
            assertFalse(viewer.contains(SHA));
        } finally {
            next.destroy();
            if (!next.waitFor(5, TimeUnit.SECONDS)) {
                next.destroyForcibly();
                assertTrue(next.waitFor(5, TimeUnit.SECONDS));
            }
            Files.delete(log);
        }
    }

    private static void waitForNext(Process next, Path log, URI page) throws Exception {
        String last = "no HTTP response";
        for (int attempt = 0; attempt < 50 && next.isAlive(); attempt++) {
            try {
                int status = http(page, null).statusCode();
                if (status == 200) return;
                last = "HTTP " + status;
            } catch (java.io.IOException starting) {
                last = starting.getClass().getSimpleName();
            }
            Thread.sleep(200);
        }
        fail("Owned Next fixture unavailable (" + last + "): " + Files.readString(log));
    }

    private HttpResponse<String> api(String jwt, String run) throws Exception {
        return http(URI.create("http://127.0.0.1:" + backendPort + "/api/vnext/workflows/" + run), jwt);
    }

    private static HttpResponse<String> http(URI url, String jwt) throws Exception {
        var request = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(20));
        if (jwt != null) request.header("Authorization", "Bearer " + jwt);
        return CLIENT.send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String owner() throws Exception { return token("fixture-owner", "owner", AUDIENCE, ISSUER, KEY); }

    private static String token(String subject, String role, String audience, String issuer, KeyPair signer) throws Exception {
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).type(JOSEObjectType.JWT).build(),
                new JWTClaimsSet.Builder().issuer(issuer).subject(subject).audience(audience)
                        .expirationTime(Date.from(Instant.now().plusSeconds(120)))
                        .claim("resource_access", Map.of(AUDIENCE, Map.of("roles", java.util.List.of(role)))).build());
        jwt.sign(new RSASSASigner(signer.getPrivate()));
        return jwt.serialize();
    }

    private static KeyPair newKey() {
        try {
            var generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return generator.generateKeyPair();
        } catch (java.security.GeneralSecurityException failed) {
            throw new AssertionError(failed);
        }
    }

    private static HttpServer gitlabFixture() {
        try {
            var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/api/v4/projects/87786140/", exchange -> {
                GITLAB_GETS.incrementAndGet();
                try (exchange) {
                    if (!exchange.getRequestMethod().equals("GET")) {
                        exchange.sendResponseHeaders(405, -1);
                        return;
                    }
                    var headers = exchange.getResponseHeaders();
                    headers.add("Content-Type", "application/json");
                    String status = FIXTURE.get();
                    boolean list = exchange.getRequestURI().getPath().endsWith("/pipelines");
                    String body;
                    if (list) {
                        boolean branch = exchange.getRequestURI().getPath().equals("/api/v4/projects/87786140/pipelines");
                        boolean found = branch && status.equals("branch-then-mr");
                        body = found ? """
                            [{"id":41,"sha":"%s","ref":"test/vn-t14/%s","status":"success"},
                             {"id":42,"sha":"%s","ref":"test/vn-t14/%s","status":"pending"}]
                            """.formatted(SHA, OP, SHA, OP) : "[]";
                        if (!status.equals("missing-pagination")) {
                            headers.add("X-Page", "1");
                            headers.add("X-Per-Page", "100");
                            headers.add("X-Total", found ? "2" : "0");
                            headers.add("X-Total-Pages", found ? "1" : "0");
                            headers.add("X-Next-Page", status.equals("next-page") ? "2" : "");
                        }
                        if (status.equals("empty") || status.equals("link-next")) {
                            String url = "http://127.0.0.1:" + server.getAddress().getPort() + exchange.getRequestURI();
                            headers.add("Link", status.equals("empty")
                                    ? "<" + url + ">; rel=\"first\", <" + url + ">; rel=\"last\""
                                    : "<" + url.replace("&page=1", "&page=2") + ">; rel=\"next\"");
                        }
                    } else {
                        String head = switch (status) {
                            case "empty", "next-page", "branch-then-mr", "link-next", "missing-pagination" -> ",\"head_pipeline\":null";
                            case "missing" -> "";
                            default -> ",\"head_pipeline\":{\"id\":" + (status.equals("malformed-id") ? "\"42\"" : "42")
                                    + ",\"sha\":\"" + (status.equals("other-sha") ? "b".repeat(40) : SHA)
                                    + "\",\"status\":\"" + (status.equals("merged") ? "success" : status) + "\"}";
                        };
                        body = """
                            {"project_id":87786140,"source_project_id":87786140,"target_project_id":87786140,
                             "source_branch":"test/vn-t14/%s","target_branch":"main","iid":713,"sha":"%s","state":"%s"%s}
                            """.formatted(OP, SHA, status.equals("merged") ? "merged" : "opened", head);
                    }
                    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            server.start();
            return server;
        } catch (java.io.IOException failed) {
            throw new AssertionError(failed);
        }
    }

    @AfterAll static void closeFixture() { GITLAB.stop(0); }

    @TestConfiguration(proxyBeanMethods = false)
    static class Fixture {
        @Bean @Primary JwtDecoder testDecoder(WorkflowDashboardSettings settings) {
            var decoder = NimbusJwtDecoder.withPublicKey((RSAPublicKey) KEY.getPublic()).build();
            WorkflowDashboardConfiguration.Enabled.validate(decoder, settings);
            return decoder;
        }

        @Bean(destroyMethod = "close") @Primary DeliveryHttpTransport fixtureGitLab() {
            return DeliveryHttpTransport.dashboardReader(URI.create("http://127.0.0.1:" + GITLAB.getAddress().getPort()),
                    Duration.ofSeconds(2), path -> Map.of());
        }

        @Bean @Primary WorkflowDashboard.Ledger fixtureLedger() {
            return (run, op) -> {
                LEDGER_READS.incrementAndGet();
                assertEquals(RUN, run.toString());
                assertEquals(OP, op.toString());
                return Optional.of(new WorkflowDashboard.Delivery(run, op, 87786140L, "test/vn-t14/" + op,
                        "main", SHA, DeliveryRecord.State.CONFIRMED, MR_STATE.get(), false, 9, 713L));
            };
        }
    }
}
