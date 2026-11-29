package io.github.qhung13.asep.integration.internal.jira;

import java.io.IOException;
import java.nio.file.Path;

/** Local activation check and post-stop cleanup for the intake unit. */
public final class VnT16IntakeCredentialCheck {
    private VnT16IntakeCredentialCheck() {}

    public static void main(String[] args) {
        try {
            if (args.length == 0) {
                check();
            } else if (args.length == 1 && "retire-failed-admission".equals(args[0])) {
                if (!"success".equals(System.getenv("SERVICE_RESULT"))) {
                    VnT16JiraAttempts.fromServiceState().retireIfStarted();
                }
            } else if (args.length == 1 && "synthetic-handoff".equals(args[0])) {
                VnT16IntakeHandoff.run(VnT16IntakeHandoff.serviceAttempts(), Path.of("/opt/asep/vn-t16/worker.py"), false);
            } else if (args.length == 1 && "retire-synthetic".equals(args[0])) {
                VnT16IntakeHandoff.serviceAttempts().retireIfStarted();
            } else if (args.length == 1 && "live-admission".equals(args[0])) {
                runtimeDirectory();
                new VnT16WorkflowAdmission(VnT16WorkflowAdmission.SOCKET).admit(VnT16JiraReader.fromServiceCredential());
            } else if (args.length == 1 && "live-investigation".equals(args[0])) {
                VnT16Investigation.live(runtimeDirectory());
            } else {
                throw new IllegalArgumentException();
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            System.exit(1);
        } catch (IOException | RuntimeException failure) {
            System.err.println("VN-T16 intake setup or retirement failed");
            System.exit(1);
        }
    }

    static Path check() throws IOException {
        Path runtime = runtimeDirectory();
        serviceCredential();
        return runtime;
    }

    static Path runtimeDirectory() throws IOException {
        Path runtime = Path.of(System.getenv("RUNTIME_DIRECTORY"));
        VnT16IntakeWorkspace.requireVolatileDirectory(runtime);
        return runtime;
    }

    static String serviceCredential() {
        return VnT16JiraReader.readCredential(Path.of(System.getenv("CREDENTIALS_DIRECTORY")).resolve("jira-read.token"));
    }
}
