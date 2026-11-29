package io.github.qhung13.asep.integration.internal.jira;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Comparator;

/** Per-run text storage inside the intake unit's volatile RuntimeDirectory. */
final class VnT16IntakeWorkspace implements AutoCloseable {
    private final Path payload;

    private VnT16IntakeWorkspace(Path runtimeDirectory) throws IOException {
        requireVolatileDirectory(runtimeDirectory);
        payload = Files.createDirectory(runtimeDirectory.resolve("jira-payload"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    static void requireVolatileDirectory(Path directory) throws IOException {
        if (!directory.isAbsolute() || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)
                || !Files.getPosixFilePermissions(directory, LinkOption.NOFOLLOW_LINKS)
                        .equals(PosixFilePermissions.fromString("rwx------"))
                || !"tmpfs".equals(Files.getFileStore(directory).type())) {
            throw new IOException("Private volatile intake directory required");
        }
    }

    @FunctionalInterface
    interface Work { void run(Path payload) throws IOException, InterruptedException; }

    static void run(Path runtime, VnT16JiraReader reader, Work work) throws IOException, InterruptedException {
        try (var workspace = new VnT16IntakeWorkspace(runtime)) {
            work.run(workspace.stage(reader.admission()));
        } finally {
            reader.retireIfStarted();
        }
    }

    static void run(Path runtime, VnT16JiraReadScope.Snapshot snapshot, Work work) throws IOException, InterruptedException {
        try (var workspace = new VnT16IntakeWorkspace(runtime)) {
            work.run(workspace.stage(snapshot));
        }
    }

    private Path stage(VnT16JiraReadScope.Snapshot snapshot) throws IOException {
        Files.createDirectory(payload.resolve("prompts"));
        Files.createDirectory(payload.resolve("workspace"));
        Path issue = Files.createFile(payload.resolve("issue.txt"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(issue, snapshot.summary() + "\n" + snapshot.description());
        return payload;
    }

    @Override
    public void close() throws IOException {
        try (var paths = Files.walk(payload)) {
            for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
    }
}
