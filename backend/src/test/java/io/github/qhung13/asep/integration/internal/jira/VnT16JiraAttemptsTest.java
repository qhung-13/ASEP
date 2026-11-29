package io.github.qhung13.asep.integration.internal.jira;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class VnT16JiraAttemptsTest {
    private static final Instant COLLECTED = Instant.parse("2026-11-07T00:00:00Z");

    @Test void eachPhaseRemainsSpentWhenAProcessExits(@TempDir Path state) throws Exception {
        expect(3, "", "push", state, COLLECTED);
        expect(0, "REQUEST", "admission", state, COLLECTED);
        expect(3, "", "admission", state, COLLECTED);
        expect(0, "REQUEST", "push", state, COLLECTED);
        expect(3, "", "push", state, COLLECTED);
        expect(0, "REQUEST", "draft", state, COLLECTED);
        expect(3, "", "draft", state, COLLECTED);
        assertFalse(Files.readString(state.resolve("jira-attempts")).contains("Fake pricing task"));
    }

    @Test void processDeathAfterReservationBlocksAllReplay(@TempDir Path state) throws Exception {
        expect(42, "REQUEST", "crash", state, COLLECTED);
        assertEquals("1 true " + COLLECTED.toEpochMilli() + " -\n", Files.readString(state.resolve("jira-attempts")));
        expect(3, "", "admission", state, COLLECTED);
        expect(3, "", "push", state, COLLECTED);
    }

    @Test void expiryPurgesMetadataWithoutResettingBudget(@TempDir Path state) throws Exception {
        expect(0, "REQUEST", "admission", state, COLLECTED);
        expect(3, "", "push", state, COLLECTED.plusSeconds(86400));
        assertEquals("retired\n", Files.readString(state.resolve("jira-attempts")));
        expect(3, "", "admission", state, COLLECTED.plusSeconds(86400));
    }

    @Test void terminationPurgesMetadataAndPreventsReuse(@TempDir Path state) throws Exception {
        expect(0, "", "retire", state, COLLECTED);
        assertFalse(Files.exists(state.resolve("jira-attempts")));
        expect(0, "REQUEST", "admission", state, COLLECTED);
        expect(0, "", "retire", state, COLLECTED);
        assertEquals("retired\n", Files.readString(state.resolve("jira-attempts")));
        expect(3, "", "admission", state, COLLECTED);
    }

    private static void expect(int code, String output, String phase, Path state, Instant now) throws Exception {
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), VnT16IntakeLifecycleFixture.class.getName(),
                phase, state.toString(), now.toString()).redirectErrorStream(true).start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), "intake subprocess timed out");
            String actual = new String(process.getInputStream().readAllBytes()).strip();
            assertEquals(code, process.exitValue(), actual);
            assertEquals(output, actual);
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
