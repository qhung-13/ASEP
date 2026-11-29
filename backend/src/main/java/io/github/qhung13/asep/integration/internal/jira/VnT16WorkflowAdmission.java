package io.github.qhung13.asep.integration.internal.jira;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** Submits only the normalized fingerprint over the local, group-protected Go admission socket. */
final class VnT16WorkflowAdmission {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    static final Path SOCKET = Path.of("/run/asep-vn-t16-admission.sock");
    private final UnixDomainSocketAddress socket;

    VnT16WorkflowAdmission(Path socket) {
        this.socket = UnixDomainSocketAddress.of(socket);
    }

    record Status(String state, String runId, String fingerprint) {}

    Status admit(VnT16JiraReader reader) throws IOException, InterruptedException {
        Status before = status();
        if ("ADMITTED".equals(before.state())) return before;
        var snapshot = reader.admission();
        if (!Set.of("Bug", "Task").contains(snapshot.issueType())
                || !Set.of("To Do", "In Progress").contains(snapshot.status())) {
            throw new IOException("FIXTURE-47 is outside the intake eligibility gate");
        }
        String fingerprint = snapshot.fingerprint();
        Status result;
        try {
            result = exchange(Map.of("action", "admit", "fingerprint", fingerprint));
        } catch (IOException uncertain) {
            // Go may have committed before the reply was lost. Never resend or read Jira again.
            result = status();
        }
        if (!"ADMITTED".equals(result.state()) || !fingerprint.equals(result.fingerprint())) {
            throw new IOException("VN-T16 admission outcome unavailable or conflicting");
        }
        return result;
    }

    Status status() throws IOException, InterruptedException {
        return exchange(Map.of("action", "status"));
    }

    private Status exchange(Map<String, String> request) throws IOException, InterruptedException {
        var decoded = exchangeJson(request);
        String state = decoded.path("state").asString();
        if ("READY".equals(state) && decoded.size() == 1) return new Status(state, "", "");
        String run = decoded.path("runId").asString();
        String fingerprint = decoded.path("fingerprint").asString();
        if (!"ADMITTED".equals(state) || decoded.size() != 3 || !validUuid(run)
                || !fingerprint.matches("[0-9a-f]{64}")) throw unavailable();
        return new Status(state, run, fingerprint);
    }

    static boolean validUuid(String value) {
        return value.matches("[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}");
    }

    JsonNode exchangeJson(Map<String, String> request) throws IOException, InterruptedException {
        return exchangeObjects(request,1024);
    }
    JsonNode exchangeObjects(Map<String, ?> request) throws IOException, InterruptedException {
        return exchangeObjects(request,8192);
    }
    private JsonNode exchangeObjects(Map<String, ?> request,int maximum) throws IOException, InterruptedException {
        try (var channel = SocketChannel.open(StandardProtocolFamily.UNIX)) {
            var pending = new FutureTask<>(() -> {
                channel.connect(socket);
                Channels.newOutputStream(channel).write(JSON.writeValueAsBytes(request));
                channel.shutdownOutput();
                byte[] reply = Channels.newInputStream(channel).readNBytes(maximum+1);
                if (reply.length == 0 || reply.length > maximum) throw unavailable();
                return JiraIssueJson.parse(reply);
            });
            Thread.startVirtualThread(pending);
            try {
                return pending.get(7, TimeUnit.SECONDS);
            } catch (ExecutionException | TimeoutException failure) {
                throw unavailable();
            } finally {
                pending.cancel(true);
            }
        }
    }

    private static IOException unavailable() {
        return new IOException("VN-T16 workflow authority unavailable");
    }
}
