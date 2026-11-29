package io.github.qhung13.asep.integration.internal.jira;

import io.github.qhung13.asep.integration.JiraReadException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

/** Subprocess fixture. All text and credentials here are synthetic. */
public final class VnT16IntakeLifecycleFixture {
    private static final Clock FIXTURE_CLOCK = Clock.fixed(Instant.parse("2026-11-07T00:00:00Z"), ZoneOffset.UTC);

    private VnT16IntakeLifecycleFixture() {}

    public static void main(String[] args) throws Exception {
        if (args[0].equals("handoff")) {
            var attempts = new VnT16JiraAttempts(Path.of(args[2]), FIXTURE_CLOCK);
            try {
                VnT16IntakeHandoff.run(attempts, Path.of(args[3]), args[1].equals("hold"));
            } catch (JiraReadException rejected) {
                System.exit(3);
            }
            return;
        }
        var clock = Clock.fixed(Instant.parse(args[2]), ZoneOffset.UTC);
        var attempts = new VnT16JiraAttempts(Path.of(args[1]), clock);
        var reader = new VnT16JiraReader(attempts, () -> {
            System.out.println("REQUEST");
            if (args[0].equals("crash")) Runtime.getRuntime().halt(42);
            return issue();
        });
        try {
            switch (args[0]) {
                case "admission", "crash" -> reader.admission();
                case "push" -> reader.beforePush();
                case "draft" -> reader.beforeDraft();
                case "retire" -> attempts.retireIfStarted();
                default -> throw new IllegalArgumentException();
            }
        } catch (JiraReadException rejected) {
            System.exit(3);
        }
    }

    private static byte[] issue() { return VnT16JiraReadScopeTest.ISSUE.getBytes(StandardCharsets.UTF_8); }
}
