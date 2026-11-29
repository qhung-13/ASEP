package io.github.qhung13.asep.integration.internal.jira;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Offline smoke run of the intake-to-worker boundary. */
final class VnT16IntakeHandoff {
    static final String DUMMY_CREDENTIAL = "dummy-intake-credential";
    private static final String SYNTHETIC_ISSUE = """
            {"key":"FIXTURE-47","id":"91142","fields":{
              "project":{"id":"91002","key":"FIXTURE"},
              "issuetype":{"id":"10003","name":"Bug","subtask":false},
              "status":{"id":"10004","name":"To Do"},
              "summary":"Synthetic VN-T16 pricing investigation",
              "description":{"version":1,"type":"doc","content":[{"type":"paragraph","content":[
                {"type":"text","text":"Synthetic input for the isolated worker."}]}]}
            }}
            """;

    private VnT16IntakeHandoff() {}

    static VnT16JiraAttempts serviceAttempts() throws IOException {
        Path state = VnT16JiraAttempts.serviceDirectory("/var/lib/asep-vn-t16-intake").resolve("synthetic-handoff");
        if (Files.notExists(state, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(state, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            // Persist creation of the smoke ledger's directory before its first reservation.
            try (var parent = java.nio.channels.FileChannel.open(state.getParent(), java.nio.file.StandardOpenOption.READ)) {
                parent.force(true);
            }
        }
        if (!Files.isDirectory(state, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Unsafe smoke state directory");
        return new VnT16JiraAttempts(state, Clock.systemUTC());
    }

    static void run(VnT16JiraAttempts attempts, Path worker, boolean hold) throws IOException, InterruptedException {
        Path runtime = VnT16IntakeCredentialCheck.runtimeDirectory();
        if (!DUMMY_CREDENTIAL.equals(VnT16IntakeCredentialCheck.serviceCredential())) {
            throw new IOException("Dummy intake credential required");
        }
        var reader = new VnT16JiraReader(attempts, () -> SYNTHETIC_ISSUE.getBytes(StandardCharsets.UTF_8));
        VnT16IntakeWorkspace.run(runtime, reader, payload -> runWorker(payload, worker, hold));
    }

    private static void runWorker(Path payload, Path worker, boolean hold) throws IOException, InterruptedException {
        Path workspace = payload.resolve("workspace");
        var command = new ArrayList<>(List.of("/usr/bin/bwrap",
                "--unshare-user", "--unshare-all", "--disable-userns", "--die-with-parent", "--new-session",
                "--cap-drop", "ALL", "--clearenv", "--setenv", "LANG", "C.UTF-8",
                "--ro-bind", "/usr/bin/python3", "/usr/bin/python3",
                "--ro-bind", "/usr/lib", "/usr/lib", "--ro-bind", "/usr/lib64", "/usr/lib64",
                "--symlink", "usr/lib", "/lib", "--symlink", "usr/lib64", "/lib64",
                "--dev", "/dev", "--tmpfs", "/tmp",
                "--ro-bind", worker.toString(), "/worker.py",
                "--ro-bind", payload.resolve("issue.txt").toString(), "/issue.txt",
                "--bind", payload.resolve("prompts").toString(), "/prompts",
                "--bind", workspace.toString(), "/workspace",
                "--remount-ro", "/", "--chdir", "/workspace",
                "/usr/bin/python3", "-I", "-B", "/worker.py", "--vn-t16-handoff"));
        if (hold) command.add("--hold");
        var process = new ProcessBuilder(command)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD)
                .start();
        try {
            process.getOutputStream().close();
            if (!process.waitFor(45, TimeUnit.SECONDS) || process.exitValue() != 0
                    || !Files.isRegularFile(workspace.resolve("agent-ready"), LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("Isolated intake worker did not complete");
            }
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }
}
