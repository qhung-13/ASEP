package io.github.qhung13.asep.integration.internal.jira;

import io.github.qhung13.asep.integration.JiraReadException;
import io.github.qhung13.asep.integration.Asep48Scope;
import java.io.IOException;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.io.CloseMode;

/** The durable slot is consumed before each request, even when the result is uncertain. */
final class VnT16JiraReader {
    private static final Path CREDENTIALS_ROOT = Path.of("/run/credentials");
    private static final Path CREDENTIAL_DIRECTORY = CREDENTIALS_ROOT.resolve("asep-vn-t16-live-intake.service");
    private static final int MAXIMUM_TOKEN_BYTES = 4096;
    private static final int MAXIMUM_EMAIL_BYTES = 254;
    private final VnT16JiraReadScope scope;
    private final Supplier<byte[]> readBody;
    private final VnT16JiraAttempts attempts;

    static VnT16JiraReader fromServiceCredential() throws IOException {
        if (!CREDENTIAL_DIRECTORY.toString().equals(System.getenv("CREDENTIALS_DIRECTORY"))) throw unavailable();
        Path credential = CREDENTIAL_DIRECTORY.resolve("jira-read.token");
        String authorization = basicAuthorization(credential);
        return new VnT16JiraReader(VnT16JiraAttempts.fromServiceState(), () -> get(new VnT16JiraReadScope().request(),
                authorization, VnT16JiraReadScope.DEADLINE));
    }

    static VnT16JiraReader fromRecoveryCredential() throws IOException {
        return fromExecutionCredential(false);
    }

    static VnT16JiraReader fromExecutionCredential(boolean asep48) throws IOException {
        Path directory=CREDENTIALS_ROOT.resolve(asep48?Asep48Scope.INTAKE_UNIT:"asep-vn-t16-execution.service");
        if(!directory.toString().equals(System.getenv("CREDENTIALS_DIRECTORY")))throw unavailable();
        String authorization=basicAuthorization(directory.resolve("jira-read.token"));
        var scope=asep48?new VnT16JiraReadScope(Asep48Scope.ISSUE):new VnT16JiraReadScope();
        return new VnT16JiraReader(executionAttempts(asep48),()->get(scope.request(),authorization,VnT16JiraReadScope.DEADLINE),scope);
    }

    static VnT16JiraAttempts executionAttempts(boolean asep48) throws IOException {
        String directory=asep48?Asep48Scope.STATE.resolve("intake").toString():"/var/lib/asep-vn-t16-recovery";
        return new VnT16JiraAttempts(VnT16JiraAttempts.serviceDirectory(directory),java.time.Clock.systemUTC());
    }

    VnT16JiraReader(VnT16JiraAttempts attempts, Supplier<byte[]> readBody) {
        this(attempts, readBody, new VnT16JiraReadScope());
    }

    VnT16JiraReader(VnT16JiraAttempts attempts, Supplier<byte[]> readBody, VnT16JiraReadScope scope) {
        this.scope = Objects.requireNonNull(scope);
        this.attempts = Objects.requireNonNull(attempts);
        this.readBody = Objects.requireNonNull(readBody);
    }

    VnT16JiraReadScope.Snapshot admission() { return read(VnT16JiraAttempts.Phase.ADMISSION); }

    void beforePush() { read(VnT16JiraAttempts.Phase.PUSH); }

    void beforeDraft() { read(VnT16JiraAttempts.Phase.DRAFT); }

    void retireIfStarted() { attempts.retireIfStarted(); }

    VnT16JiraReadScope.Snapshot investigation(String admittedFingerprint) {
        attempts.reserveInvestigation(admittedFingerprint);
        var snapshot = snapshot();
        if (!admittedFingerprint.equals(snapshot.fingerprint())) {
            throw new JiraReadException(JiraReadException.Reason.REQUEST_REJECTED);
        }
        return snapshot;
    }

    private VnT16JiraReadScope.Snapshot read(VnT16JiraAttempts.Phase phase) {
        attempts.reserve(phase);
        var snapshot = snapshot();
        attempts.confirm(phase, snapshot.fingerprint());
        return snapshot;
    }

    private VnT16JiraReadScope.Snapshot snapshot() {
        byte[] body = null;
        try {
            body = readBody.get();
            return scope.decode(body);
        } catch (RuntimeException failure) {
            throw failure instanceof JiraReadException safe ? safe : unavailable();
        } finally {
            if (body != null) Arrays.fill(body, (byte) 0);
        }
    }

    static String readCredential(Path file) {
        String token = readCredential(file, MAXIMUM_TOKEN_BYTES, false);
        if (token.endsWith("\n")) token = token.substring(0, token.length() - 1);
        // The offline smoke credential retains its single-token format.
        if (!token.matches("[A-Za-z0-9._~+/-]+=*")) throw unavailable();
        return token;
    }

    static String basicAuthorization(Path file) {
        String pair = readCredential(file, MAXIMUM_EMAIL_BYTES + 1 + MAXIMUM_TOKEN_BYTES, true);
        int separator = pair.indexOf(':');
        if (separator < 1 || separator > MAXIMUM_EMAIL_BYTES
                || !pair.substring(0, separator).matches("[A-Za-z0-9._+-]+@serviceaccount\\.atlassian\\.com")
                || pair.length() - separator - 1 > MAXIMUM_TOKEN_BYTES
                || !pair.substring(separator + 1).matches("[\\x21-\\x7e]+")) throw unavailable();
        byte[] bytes = pair.getBytes(StandardCharsets.US_ASCII);
        try {
            return "Basic " + Base64.getEncoder().encodeToString(bytes);
        } finally {
            Arrays.fill(bytes, (byte) 0);
        }
    }

    private static String readCredential(Path file, int maximumBytes, boolean allowSystemdMount) {
        try {
            var attrs = Files.readAttributes(file, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (!attrs.isRegularFile() || !privatePermissions(file, attrs, allowSystemdMount)
                    || ((Number) Files.getAttribute(file, "unix:nlink", LinkOption.NOFOLLOW_LINKS)).intValue() != 1
                    || attrs.size() > maximumBytes) throw unavailable();
            try (var input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = input.readNBytes(maximumBytes + 1);
                try {
                    if (bytes.length > maximumBytes) throw unavailable();
                    return new String(bytes, StandardCharsets.US_ASCII);
                } finally {
                    Arrays.fill(bytes, (byte) 0);
                }
            }
        } catch (IOException | RuntimeException failure) {
            throw unavailable();
        }
    }

    private static boolean privatePermissions(Path file, PosixFileAttributes attrs, boolean allowSystemdMount)
            throws IOException {
        if (attrs.permissions().equals(PosixFilePermissions.fromString("r--------"))) return true;
        // Systemd can grant the dynamic UID read access through an ACL whose mask appears as 0440.
        Path directory = file.getParent();
        return allowSystemdMount && attrs.permissions().equals(PosixFilePermissions.fromString("r--r-----"))
                && directory != null && CREDENTIALS_ROOT.equals(directory.getParent())
                && directory.toString().equals(System.getenv("CREDENTIALS_DIRECTORY"))
                && Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                && ((Number) Files.getAttribute(file, "unix:uid", LinkOption.NOFOLLOW_LINKS)).intValue() == 0
                && ((Number) Files.getAttribute(file, "unix:gid", LinkOption.NOFOLLOW_LINKS)).intValue() == 0
                && Files.getFileStore(file).isReadOnly();
    }

    static byte[] get(HttpRequest scope, String authorization, Duration deadline) {
        var request = new HttpGet(scope.uri());
        scope.headers().map().forEach((name, values) -> values.forEach(value -> request.addHeader(name, value)));
        request.setHeader("Authorization", authorization);
        var config = RequestConfig.custom().setAuthenticationEnabled(false).setProtocolUpgradeEnabled(false).build();
        var client = HttpClients.custom().disableAutomaticRetries().disableRedirectHandling()
                .disableCookieManagement().disableContentCompression().setDefaultRequestConfig(config).build();
        var pending = new FutureTask<>(() -> client.execute(request, response -> {
            if (response.getCode() != 200) throw unavailable();
            Header type = response.getFirstHeader("Content-Type");
            Header encoding = response.getFirstHeader("Content-Encoding");
            var entity = response.getEntity();
            int maximum = VnT16JiraReadScope.LIMITS.responseBytes();
            if (type == null || !type.getValue().matches("(?i)application/json(?:;\\s*charset=utf-8)?")
                    || encoding != null && !"identity".equalsIgnoreCase(encoding.getValue())
                    || entity == null || entity.getContentLength() > maximum) throw JiraIssueJson.invalid();
            byte[] body = entity.getContent().readNBytes(maximum + 1);
            if (body.length > maximum) throw JiraIssueJson.invalid();
            return body;
        }));
        try {
            Thread.startVirtualThread(pending);
            return pending.get(deadline.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw unavailable();
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof JiraReadException safe) throw safe;
            throw unavailable();
        } catch (TimeoutException timeout) {
            throw unavailable();
        } finally {
            request.cancel();
            pending.cancel(true);
            client.close(CloseMode.IMMEDIATE);
        }
    }

    private static JiraReadException unavailable() {
        return new JiraReadException(JiraReadException.Reason.UNAVAILABLE);
    }

}
