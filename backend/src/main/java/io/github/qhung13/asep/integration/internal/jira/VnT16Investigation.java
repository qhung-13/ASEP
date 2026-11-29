package io.github.qhung13.asep.integration.internal.jira;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Trusted supervision for one Owner-approved investigation on the held run. */
final class VnT16Investigation {
    private static final String SUPERVISOR = "/opt/asep/vn-t16-live/vn_t16_investigate.py";

    private VnT16Investigation() {}

    @FunctionalInterface
    interface Work { void run(Path payload, Duration remaining) throws IOException, InterruptedException; }

    static void live(Path runtime) throws IOException, InterruptedException {
        String runId = System.getenv("ASEP_VN_T16_INVESTIGATION_RUN");
        if (runId == null || !VnT16WorkflowAdmission.validUuid(runId)) throw unavailable();
        runSupervisor(List.of("--check"), Duration.ofSeconds(10));
        run(runtime, new VnT16WorkflowAdmission(VnT16WorkflowAdmission.SOCKET),
                VnT16JiraReader.fromServiceCredential(), runId,
                (payload, remaining) -> runSupervisor(List.of(payload.toString()), remaining));
    }

    static void run(Path runtime, VnT16WorkflowAdmission authority, VnT16JiraReader reader, String runId, Work work)
            throws IOException, InterruptedException {
        var held = authority.status();
        if (!"ADMITTED".equals(held.state()) || !runId.equals(held.runId())) throw unavailable();
        var snapshot = reader.investigation(held.fingerprint());
        if (!Set.of("Bug", "Task").contains(snapshot.issueType())
                || !Set.of("To Do", "In Progress").contains(snapshot.status())) throw unavailable();

        // Never resend a lost start. Only a fresh, confirmed permit can launch the worker.
        Instant requested = Instant.now();
        var permit = authority.exchangeJson(Map.of("action", "start-investigation", "runId", runId,
                "fingerprint", snapshot.fingerprint()));
        String task = permit.path("taskId").asString();
        String attempt = permit.path("attemptId").asString();
        if (permit.size() != 5 || !runId.equals(permit.path("runId").asString())
                || !VnT16WorkflowAdmission.validUuid(task) || !VnT16WorkflowAdmission.validUuid(attempt)) {
            throw unavailable();
        }
        Instant modelDeadline = Instant.parse(permit.path("modelDeadline").asString());
        Instant runDeadline = Instant.parse(permit.path("runDeadline").asString());
        if (!Duration.between(modelDeadline, runDeadline).equals(Duration.ofSeconds(255))) throw unavailable();
        Instant localLimit = requested.plusSeconds(45);
        Instant deadline = modelDeadline.isBefore(localLimit) ? modelDeadline : localLimit;
        try {
            VnT16IntakeWorkspace.run(runtime, snapshot, payload -> {
                Duration remaining = Duration.between(Instant.now(), deadline);
                if (remaining.isNegative() || remaining.isZero()) throw unavailable();
                work.run(payload, remaining);
            });
        } catch (IOException | RuntimeException failure) {
            finish(authority, runId, task, attempt, "FAILED");
            throw unavailable();
        }
        finish(authority, runId, task, attempt, "SUCCEEDED");
    }

    private static void finish(VnT16WorkflowAdmission authority, String run, String task, String attempt, String result)
            throws IOException, InterruptedException {
        var reply = authority.exchangeJson(Map.of("action", "finish-investigation", "runId", run,
                "taskId", task, "attemptId", attempt, "outcome", result));
        if (reply.size() != 1 || !result.equals(reply.path("outcome").asString())) throw unavailable();
    }

    private static void runSupervisor(List<String> arguments, Duration duration) throws IOException, InterruptedException {
        var command = new ArrayList<>(List.of("/usr/bin/python3", "-I", "-B", SUPERVISOR));
        command.addAll(arguments);
        var builder = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().clear();
        var process = builder.start();
        try {
            process.getOutputStream().close();
            if (!process.waitFor(duration.toNanos(), TimeUnit.NANOSECONDS) || process.exitValue() != 0) {
                throw unavailable();
            }
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
            }
        }
    }

    private static IOException unavailable() { return new IOException("VN-T16 investigation unavailable"); }
}
