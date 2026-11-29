package io.github.qhung13.asep.codedelivery;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class IsolatedPricingVerifierTest {
    @TempDir Path directory;

    @Test void timeoutStopsTheOwnedChildBeforeTheParentCanOrphanIt() throws Exception {
        Path marker = directory.resolve("child.pid");
        var command = List.of("/usr/bin/python3", "-I", "-B", "-c", """
                import pathlib, subprocess, sys
                child = subprocess.Popen([
                    "/usr/bin/python3", "-I", "-B", "-c", "import time; time.sleep(7)", sys.argv[1]
                ])
                pathlib.Path(sys.argv[1]).write_text(str(child.pid))
                child.wait()
                """, marker.toString());
        try {
            assertTimeout(Duration.ofSeconds(4), () -> assertThrows(IllegalStateException.class,
                    () -> IsolatedPricingVerifier.command(command, Duration.ofMillis(900), 128)));
            long pid = Long.parseLong(Files.readString(marker));
            assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "owned child survived timeout");
        } finally {
            // Keep a failing regression from leaving its own child running.
            if (Files.isRegularFile(marker)) {
                var child = ProcessHandle.of(Long.parseLong(Files.readString(marker)))
                        .filter(handle -> Arrays.asList(handle.info().arguments().orElse(new String[0]))
                                .contains(marker.toString()));
                if (child.isPresent() && child.orElseThrow().destroyForcibly()) {
                    child.orElseThrow().onExit().get(10, TimeUnit.SECONDS);
                }
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"memory", "disk"})
    void realResourceErrorsCannotTurnEvenCompleteOutputIntoVerification(String fault) throws Exception {
        String results = IntStream.rangeClosed(1, 8)
                .mapToObj(n -> "{\"name\":\"fixture-" + n + "\",\"passed\":true}")
                .collect(Collectors.joining(","));
        String report = "{\"profile\":\"vn-t16-pricing-oracle-v1\",\"discovered\":8,\"executed\":8,"
                + "\"skipped\":0,\"failed\":0,\"results\":[" + results + "]}";
        var command = List.of("/usr/bin/python3", "-I", "-B", "-c", """
                import errno, resource, sys
                print(sys.argv[2], flush=True)
                if sys.argv[1] == "memory":
                    resource.setrlimit(resource.RLIMIT_AS, (64 << 20, 64 << 20))
                    try:
                        bytearray(128 << 20)
                    except MemoryError:
                        sys.exit(73)
                else:
                    try:
                        with open("/dev/full", "wb", buffering=0) as device:
                            device.write(b"x")
                    except OSError as error:
                        if error.errno == errno.ENOSPC:
                            sys.exit(74)
                sys.exit(75)
                """, fault, report);
        var result = IsolatedPricingVerifier.command(command, Duration.ofSeconds(5), 4096);
        assertEquals(fault.equals("memory") ? 73 : 74, result.exitCode());
        assertArrayEquals((report + "\n").getBytes(StandardCharsets.UTF_8), result.output());
        assertEquals(8, VnT16PricingController.parse(new VnT16PricingController.Result(0, result.output()))
                .path("executed").asInt());
        assertThrows(IllegalStateException.class, () -> VnT16PricingController.parse(result));
    }
}
