package io.github.qhung13.asep.integration;

import java.nio.file.Path;
import java.util.UUID;

/** The approved, independent MVP acceptance subject and one operation slot. */
public final class Asep48Scope {
    public static final String ISSUE = "FIXTURE-48";
    public static final String POLICY = "vnext-mvp-pricing-fixture-v1";
    public static final UUID COMMAND = UUID.fromString("00000000-0000-4000-8000-000000003001");
    public static final UUID OPERATION = UUID.fromString("00000000-0000-4000-8000-000000003002");
    public static final UUID GRANT = UUID.fromString("00000000-0000-4000-8000-000000003003");
    public static final Path INSTALL = Path.of("/opt/asep/mvp-asep48");
    public static final Path CONFIG = Path.of("/etc/asep/mvp-asep48");
    public static final Path STATE = Path.of("/var/lib/asep-mvp-asep48");
    public static final Path SOCKET = Path.of("/run/asep-mvp-asep48.sock");
    public static final String INTAKE_UNIT = "asep-mvp-asep48-intake.service";
    public static final String RUNTIME = "/run/asep-mvp-asep48-intake";
    public static final String DELIVERY_UNIT = "asep-mvp-asep48-delivery.service";

    private Asep48Scope() {}
}
