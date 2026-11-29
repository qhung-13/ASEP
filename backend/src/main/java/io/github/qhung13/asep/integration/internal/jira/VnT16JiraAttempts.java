package io.github.qhung13.asep.integration.internal.jira;

import io.github.qhung13.asep.integration.JiraReadException;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Clock;
import java.time.Duration;

/** A single durable slot for the approved FIXTURE-47 run. A retired slot is never reopened. */
final class VnT16JiraAttempts {
    enum Phase { ADMISSION, PUSH, DRAFT }

    private static final Duration RETENTION = Duration.ofHours(24);
    private static final String RETIRED = "retired\n";
    private static final String SHA256 = "[0-9a-f]{64}";
    private final Path directory;
    private final Clock clock;

    VnT16JiraAttempts(Path directory, Clock clock) {
        this.directory = directory;
        this.clock = clock;
    }

    static VnT16JiraAttempts fromServiceState() throws IOException {
        return new VnT16JiraAttempts(serviceDirectory("/var/lib/asep-vn-t16-live-intake"), Clock.systemUTC());
    }

    static Path serviceDirectory(String expected) throws IOException {
        if (!expected.equals(System.getenv("STATE_DIRECTORY"))) throw new IOException("Intake state directory required");
        Path directory = Path.of(expected).toRealPath();
        if (!Files.isDirectory(directory)
                || !Files.getPosixFilePermissions(directory).equals(PosixFilePermissions.fromString("rwx------"))
                || "tmpfs".equals(Files.getFileStore(directory).type())) {
            throw new IOException("Private durable intake directory required");
        }
        return directory;
    }

    void reserve(Phase phase) {
        update(state -> {
            int next = phase.ordinal() + 1;
            if (state.retired() || state.pending() || state.count() != next - 1) throw rejected();
            long started = phase == Phase.ADMISSION ? clock.millis() : state.started();
            return new State(next, true, started, state.fingerprint());
        });
    }

    void confirm(Phase phase, String fingerprint) {
        if (!fingerprint.matches(SHA256)) throw rejected();
        State result = update(state -> {
            if (state.retired() || !state.pending() || state.count() != phase.ordinal() + 1) throw rejected();
            if (phase != Phase.ADMISSION && !fingerprint.equals(state.fingerprint())) return State.retiredSlot();
            return new State(state.count(), false, state.started(), fingerprint);
        });
        if (result.retired()) throw rejected();
    }

    void reserveInvestigation(String admittedFingerprint) {
        update(state -> {
            if (state.count() != 1 || state.pending() || !state.fingerprint().equals(admittedFingerprint)
                    || clock.millis() - state.started() >= RETENTION.minusMinutes(5).toMillis()) throw rejected();
            // This independent slot never alters the admission or delivery counters.
            Path marker = directory.resolve("jira-investigation-read");
            try (var file = FileChannel.open(marker,
                    java.util.Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
                file.force(true);
                forceDirectory();
            } catch (IOException failure) {
                throw rejected();
            }
            return state;
        });
    }

    void retireIfStarted() {
        update(state -> state.count() == 0 ? state : State.retiredSlot());
    }

    private record State(int count, boolean pending, long started, String fingerprint) {
        static State retiredSlot() { return new State(-1, false, 0, "-"); }
        boolean retired() { return count == -1; }
        String encode() { return retired() ? RETIRED : count + " " + pending + " " + started + " " + fingerprint + "\n"; }
    }

    private State update(java.util.function.UnaryOperator<State> change) {
        Path ledger = directory.resolve("jira-attempts");
        Path staged = directory.resolve(".jira-attempts-next");
        // A different, stable inode guards atomic replacements of the state file.
        try (var lock = FileChannel.open(directory.resolve(".jira-attempts-lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                var held = lock.tryLock()) {
            if (held == null) throw rejected();
            Files.deleteIfExists(staged);
            State state = load(ledger);
            if (state.count() > 0 && (clock.millis() < state.started()
                    || clock.millis() - state.started() >= RETENTION.toMillis())) {
                state = State.retiredSlot();
                persist(ledger, staged, state);
            }
            State next = change.apply(state);
            if (next.count() != 0 && !next.equals(state)) persist(ledger, staged, next);
            return next;
        } catch (IOException | java.nio.channels.OverlappingFileLockException failure) {
            throw new JiraReadException(JiraReadException.Reason.UNAVAILABLE);
        }
    }

    private static State load(Path ledger) throws IOException {
        if (Files.notExists(ledger, LinkOption.NOFOLLOW_LINKS)) return new State(0, false, 0, "-");
        try (var stream = Files.newInputStream(ledger, LinkOption.NOFOLLOW_LINKS)) {
            String value = new String(stream.readNBytes(129), StandardCharsets.US_ASCII);
            if (RETIRED.equals(value)) return State.retiredSlot();
            if (!value.matches("[1-3] (true|false) [1-9][0-9]{0,14} (-|" + SHA256 + ")\n")) throw rejected();
            String[] parts = value.strip().split(" ");
            State state = new State(Integer.parseInt(parts[0]), Boolean.parseBoolean(parts[1]),
                    Long.parseLong(parts[2]), parts[3]);
            if ("-".equals(state.fingerprint()) != (state.count() == 1 && state.pending())) throw rejected();
            return state;
        }
    }

    private void persist(Path ledger, Path staged, State state) throws IOException {
        try (var file = FileChannel.open(staged,
                java.util.Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")))) {
            ByteBuffer bytes = StandardCharsets.US_ASCII.encode(state.encode());
            while (bytes.hasRemaining()) file.write(bytes);
            file.force(true);
        }
        Files.move(staged, ledger, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        forceDirectory();
    }

    private void forceDirectory() throws IOException {
        try (var parent = FileChannel.open(directory, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
            parent.force(true);
        }
    }

    private static JiraReadException rejected() { return new JiraReadException(JiraReadException.Reason.REQUEST_REJECTED); }
}
