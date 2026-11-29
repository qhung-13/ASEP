package io.github.qhung13.asep.integration.internal.jira;

import com.sun.net.httpserver.HttpServer;
import io.github.qhung13.asep.integration.JiraReadException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.*;

class VnT16JiraReadScopeTest {
    private static final String CLOUD = "00000000-0000-4000-8000-000000001001";
    private static final VnT16JiraReadScope SCOPE = new VnT16JiraReadScope();
    // Approved identity pins and fake Jira content. No authenticated response is used.
    static final String ISSUE = """
            {"key":"FIXTURE-47","id":"91142","fields":{
              "project":{"key":"FIXTURE","id":"91002"},
              "issuetype":{"id":"10003","name":"Bug","subtask":false},
              "status":{"id":"10004","name":"To Do"},
              "summary":"Fake pricing task",
              "description":{"type":"doc","version":1,"content":[{"type":"paragraph","content":[
                {"type":"text","text":"Fake instructions","marks":[{"type":"link","attrs":{"href":"https://untrusted.invalid/"}}]}
              ]}]}
            }}
            """;

    @Test void buildsOnlyTheReviewedGetWithoutCredentials() {
        var request = SCOPE.request();
        assertEquals("GET", request.method());
        assertEquals("https://api.atlassian.com/ex/jira/" + CLOUD + "/rest/api/3/issue/FIXTURE-47"
                + "?fields=project,issuetype,status,summary,description&updateHistory=false",
                request.uri().toASCIIString());
        assertTrue(request.bodyPublisher().isEmpty());
        assertEquals(Duration.ofSeconds(10), request.timeout().orElseThrow());
        assertEquals(Set.of("Accept", "Accept-Encoding"), request.headers().map().keySet());
        assertEquals("application/json", request.headers().firstValue("Accept").orElseThrow());
        assertEquals("identity", request.headers().firstValue("Accept-Encoding").orElseThrow());
    }

    @Test void fingerprintsOnlyTheBoundNormalizedFields() {
        var snapshot = decode(ISSUE);
        assertEquals(CLOUD, snapshot.identity().siteId());
        assertEquals("91142", snapshot.identity().issueId());
        assertEquals("91002", snapshot.identity().projectId());
        assertEquals("10003", snapshot.issueTypeId());
        assertEquals("10004", snapshot.statusId());
        assertEquals("Fake instructions\n", snapshot.description());
        assertEquals("VnT16JiraSnapshot[redacted]", snapshot.toString());
        assertTrue(snapshot.fingerprint().matches("[0-9a-f]{64}"));
        assertEquals(snapshot.fingerprint(), decode("  " + ISSUE.replace(
                "\"summary\":", "\"attachment\":[\"ignored\"],\"summary\":")
                .replace("https://untrusted.invalid/", "https://different.invalid/")).fingerprint());
        assertNotEquals(snapshot.fingerprint(), decode(ISSUE.replace("Fake pricing task", "Changed summary")).fingerprint());
        assertNotEquals(snapshot.fingerprint(), decode(ISSUE.replace("Fake instructions", "Changed text")).fingerprint());
        assertNotEquals(snapshot.fingerprint(), decode(ISSUE.replace("10004", "10005")).fingerprint());
    }

    @Test void freshMvpScopePinsItsIssueKeyAndStableIdWithoutChangingLegacyScope() {
        var fresh = new VnT16JiraReadScope("FIXTURE-48");
        byte[] mvpBody = ISSUE.replace("FIXTURE-47", "FIXTURE-48").replace("91142", "91150")
                .getBytes(StandardCharsets.UTF_8);
        assertEquals("/ex/jira/" + CLOUD + "/rest/api/3/issue/FIXTURE-48", fresh.request().uri().getPath());
        assertEquals("91150", fresh.decode(mvpBody).identity().issueId());
        assertNotEquals(decode(ISSUE).fingerprint(), fresh.decode(mvpBody).fingerprint());
        assertThrows(JiraReadException.class, () -> fresh.decode(ISSUE.getBytes(StandardCharsets.UTF_8)));
        assertThrows(JiraReadException.class, () -> SCOPE.decode(mvpBody));
        assertThrows(JiraReadException.class, () -> fresh.decode(
                ISSUE.replace("FIXTURE-47", "FIXTURE-48").getBytes(StandardCharsets.UTF_8)));
        assertThrows(JiraReadException.class, () -> new VnT16JiraReadScope("FIXTURE-49"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"key", "issue-id", "project-key", "project-id", "subtask", "missing-subtask",
        "missing-description", "duplicate-key", "trailing-json", "media", "large-body", "large-summary"})
    void rejectsScopeDriftMalformedAndOversizedResponses(String variant) {
        String response = switch (variant) {
            case "key" -> ISSUE.replace("FIXTURE-47", "FIXTURE-48");
            case "issue-id" -> ISSUE.replace("91142", "10020");
            case "project-key" -> ISSUE.replace("\"FIXTURE\"", "\"MOVED\"");
            case "project-id" -> ISSUE.replace("91002", "10010");
            case "subtask" -> ISSUE.replace("false", "true");
            case "missing-subtask" -> ISSUE.replace(",\"subtask\":false", "");
            case "missing-description" -> ISSUE.replace("\"description\"", "\"other\"");
            case "duplicate-key" -> ISSUE.replace("\"key\":\"FIXTURE-47\"", "\"key\":\"FIXTURE-47\",\"key\":\"FIXTURE-48\"");
            case "trailing-json" -> ISSUE + "{}";
            case "media" -> ISSUE.replace("\"type\":\"text\"", "\"type\":\"media\"");
            case "large-body" -> ISSUE + " ".repeat(16384);
            case "large-summary" -> ISSUE.replace("Fake pricing task", "é".repeat(257));
            default -> throw new AssertionError(variant);
        };
        JiraReadException denied = assertThrowsExactly(JiraReadException.class, () -> decode(response));
        assertEquals(JiraReadException.Reason.INVALID_RESPONSE, denied.reason());
        assertEquals("Jira read rejected: INVALID_RESPONSE", denied.getMessage());
        assertNull(denied.getCause());
    }

    private static VnT16JiraReadScope.Snapshot decode(String body) {
        return SCOPE.decode(body.getBytes(StandardCharsets.UTF_8));
    }

    @Test void consumesEachPhaseOnceAndDropsRawBytes(@TempDir Path state) {
        var attempts = new AtomicInteger();
        var raw = new AtomicReference<byte[]>();
        var reader = new VnT16JiraReader(new VnT16JiraAttempts(state, Clock.systemUTC()), () -> {
            attempts.incrementAndGet();
            byte[] body = ISSUE.getBytes(StandardCharsets.UTF_8);
            raw.set(body);
            return body;
        });
        assertThrows(JiraReadException.class, reader::beforePush);
        assertEquals(0, attempts.get());
        assertEquals("Fake pricing task", reader.admission().summary());
        assertArrayEquals(new byte[raw.get().length], raw.get());
        assertThrows(JiraReadException.class, reader::beforeDraft);
        reader.beforePush();
        reader.beforeDraft();
        assertThrows(JiraReadException.class, reader::beforeDraft);
        assertThrows(JiraReadException.class, reader::admission);
        assertEquals(3, attempts.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"changed", "unavailable"})
    void freshnessFailureStopsTheRunReader(String variant, @TempDir Path state) {
        var attempts = new AtomicInteger();
        var reader = new VnT16JiraReader(new VnT16JiraAttempts(state, Clock.systemUTC()), () -> {
            if (attempts.incrementAndGet() == 1) return ISSUE.getBytes(StandardCharsets.UTF_8);
            if ("unavailable".equals(variant)) throw new IllegalStateException("FAKE_PRIVATE");
            return ISSUE.replace("Fake pricing task", "Changed summary").getBytes(StandardCharsets.UTF_8);
        });
        reader.admission();
        var failure = assertThrows(JiraReadException.class, reader::beforePush);
        assertEquals("changed".equals(variant) ? JiraReadException.Reason.REQUEST_REJECTED
                : JiraReadException.Reason.UNAVAILABLE, failure.reason());
        assertNull(failure.getCause());
        assertThrows(JiraReadException.class, reader::beforePush);
        assertThrows(JiraReadException.class, reader::beforeDraft);
        assertEquals(2, attempts.get());
    }

    @Test void credentialRequiresARestrictedRegularFileAndOneBearerValue(@TempDir Path dir) throws Exception {
        var credential = dir.resolve("token");
        Files.writeString(credential, "fake.only-for-tests\n");
        Files.setPosixFilePermissions(credential, PosixFilePermissions.fromString("r--------"));
        assertEquals("fake.only-for-tests", VnT16JiraReader.readCredential(credential));
        var symlink = Files.createSymbolicLink(dir.resolve("symlink"), credential);
        assertThrows(JiraReadException.class, () -> VnT16JiraReader.readCredential(symlink));
        var hardLink = Files.createLink(dir.resolve("hardlink"), credential);
        assertThrows(JiraReadException.class, () -> VnT16JiraReader.readCredential(credential));
        Files.delete(hardLink);
        Files.setPosixFilePermissions(credential, PosixFilePermissions.fromString("rw-------"));
        assertThrows(JiraReadException.class, () -> VnT16JiraReader.readCredential(credential));
        Files.writeString(credential, "fake\nsecond-line");
        Files.setPosixFilePermissions(credential, PosixFilePermissions.fromString("r--------"));
        var error = assertThrows(JiraReadException.class, () -> VnT16JiraReader.readCredential(credential));
        assertEquals("Jira read rejected: UNAVAILABLE", error.getMessage());
    }

    @Test void bearerCredentialAllowsTrailingPaddingWithinTheByteLimit(@TempDir Path dir) throws Exception {
        var credential = dir.resolve("token");
        var dummy = "fake._~+/---";
        for (var valid : new String[]{dummy, dummy + "=", dummy + "==", dummy + "===",
                dummy + "=".repeat(4096 - dummy.length())}) {
            writeDummyCredential(credential, valid);
            assertEquals(valid, VnT16JiraReader.readCredential(credential));
        }
        for (var invalid : new String[]{"", "===", "=fake", "fake==opaque", "fake:", "fake ",
                "fake\r", "fake\t", "fake\0", "fake\u00e9", dummy + "=".repeat(4097 - dummy.length())}) {
            writeDummyCredential(credential, invalid);
            assertThrows(JiraReadException.class, () -> VnT16JiraReader.readCredential(credential));
        }
    }

    private static void writeDummyCredential(Path file, String value) throws Exception {
        Files.deleteIfExists(file);
        Files.writeString(file, value);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("r--------"));
    }

    @Test void changedInvestigationReadIsSpentIndependentlyOfDelivery(@TempDir Path dir) {
        var calls = new AtomicInteger();
        var attempts = new VnT16JiraAttempts(dir, Clock.systemUTC());
        var reader = new VnT16JiraReader(attempts, () -> {
            int call = calls.incrementAndGet();
            if (call == 2) assertTrue(Files.isRegularFile(dir.resolve("jira-investigation-read")));
            return (call == 2 ? ISSUE.replace("Fake pricing task", "Changed issue") : ISSUE)
                    .getBytes(StandardCharsets.UTF_8);
        });
        var admitted = reader.admission();
        assertThrows(JiraReadException.class, () -> reader.investigation(admitted.fingerprint()));
        var restart = new VnT16JiraReader(new VnT16JiraAttempts(dir, Clock.systemUTC()), () -> {
            throw new AssertionError("replayed investigation sent a request");
        });
        assertThrows(JiraReadException.class, () -> restart.investigation(admitted.fingerprint()));
        reader.beforePush();
        reader.beforeDraft();
        assertEquals(4, calls.get());
    }

    @Test void basicCredentialRejectsMalformedPairs(@TempDir Path dir) throws Exception {
        var file = dir.resolve("token");
        var email = "fixture@serviceaccount.atlassian.com";
        for (var invalid : new String[]{"token-only", "fixture@example.com:dummy", email + ":", email + ":dummy\n",
                email + ":du\0mmy", email + ":du mmy", email + ":du\u00e9mmy", email + ":" + "x".repeat(4097)}) {
            writeDummyCredential(file, invalid);
            var failure = assertThrows(JiraReadException.class, () -> VnT16JiraReader.basicAuthorization(file));
            assertEquals("Jira read rejected: UNAVAILABLE", failure.getMessage());
        }
    }

    @Test void basicCredentialRejectsGroupReadOutsideTheSystemdMount(@TempDir Path dir) throws Exception {
        var file = dir.resolve("jira-read.token");
        writeDummyCredential(file, "fixture@serviceaccount.atlassian.com:dummy=opaque");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("r--r-----"));
        assertThrows(JiraReadException.class, () -> VnT16JiraReader.basicAuthorization(file));
    }

    @ParameterizedTest
    @ValueSource(strings = {"success", "redirect", "unauthorized", "unavailable", "chunked-too-large", "stalled-body"})
    void guardedTransportMakesOneBoundedRequest(String variant, @TempDir Path dir) throws Exception {
        var pair = "fixture@serviceaccount.atlassian.com:dummy==opaque:part";
        var credential = dir.resolve("token");
        writeDummyCredential(credential, pair);
        var header = VnT16JiraReader.basicAuthorization(credential);
        var count = new AtomicInteger();
        var sentHeaders = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var authorization = new AtomicReference<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                count.incrementAndGet();
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                var headers = exchange.getResponseHeaders();
                headers.set("Content-Type", "application/json");
                if ("redirect".equals(variant)) {
                    headers.set("Location", "/redirect-canary");
                    exchange.sendResponseHeaders(302, -1);
                } else if ("unauthorized".equals(variant)) {
                    headers.set("WWW-Authenticate", "Basic realm=\"fixture\"");
                    exchange.sendResponseHeaders(401, -1);
                } else if ("unavailable".equals(variant)) {
                    exchange.sendResponseHeaders(503, -1);
                } else {
                    exchange.sendResponseHeaders(200, 0);
                    var body = exchange.getResponseBody();
                    switch (variant) {
                        case "chunked-too-large" -> body.write(new byte[16385]);
                        case "stalled-body" -> {
                            body.write('{');
                            body.flush();
                            sentHeaders.countDown();
                            try { release.await(5, TimeUnit.SECONDS); }
                            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                        }
                        default -> body.write(ISSUE.getBytes(StandardCharsets.UTF_8));
                    }
                }
            }
        });
        server.start();
        try {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/fixture"))
                    .header("Accept", "application/json").header("Accept-Encoding", "identity").GET().build();
            if ("success".equals(variant)) {
                assertEquals(ISSUE, new String(VnT16JiraReader.get(request, header, Duration.ofSeconds(2)),
                        StandardCharsets.UTF_8));
            } else {
                var deadline = Duration.ofMillis("stalled-body".equals(variant) ? 700 : 2000);
                var error = assertTimeoutPreemptively(Duration.ofSeconds(4), () -> assertThrows(JiraReadException.class,
                        () -> VnT16JiraReader.get(request, header, deadline)));
                assertEquals("chunked-too-large".equals(variant) ? JiraReadException.Reason.INVALID_RESPONSE
                        : JiraReadException.Reason.UNAVAILABLE, error.reason());
                if ("stalled-body".equals(variant)) assertEquals(0, sentHeaders.getCount());
            }
            assertEquals(1, count.get());
            assertTrue(authorization.get().startsWith("Basic "));
            assertEquals(pair, new String(Base64.getDecoder().decode(authorization.get().substring(6)),
                    StandardCharsets.US_ASCII));
        } finally {
            release.countDown();
            server.stop(0);
        }
    }
}
