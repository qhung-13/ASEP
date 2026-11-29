package io.github.qhung13.asep.codedelivery;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.postgresql.ds.PGSimpleDataSource;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class TestProjectRestorePostgresTest {
    @TempDir Path directory;

    @Test void olderRestoreFreezesDeliveryAndClaimsBackupReconcilesByReadOnly() throws Exception {
        assumeTrue(Boolean.getBoolean("asep.delivery.restore"), "Use owned RF-18 delivery harness");
        var originalDatabase = DeliveryDatabaseFixture.runtime();
        String container = ownedContainer(originalDatabase);
        String originalName = originalDatabase.getDatabaseName();
        try (var fixture = new ProtectedDeliveryExecutorPostgresTest.Scenario(directory)) {
            var request = fixture.store.request();
            String oldArchive = "/tmp/vn-t17-before.dump";
            dump(container, originalName, oldArchive);

            fixture.remote.loseMr = true;
            fixture.remote.beforeMr = () -> fixture.remote.hideMrs = true;
            TestProjectDeliveryRecord checkpoint;
            try (var executor = ProtectedDeliveryExecutor.open(fixture.context, true, true)) {
                checkpoint = executor.run();
                assertEquals(DeliveryRecord.State.CONFIRMED, checkpoint.push());
                assertEquals(DeliveryRecord.State.UNKNOWN, checkpoint.mergeRequest());
                assertTrue(checkpoint.pushClaimed() && checkpoint.mrClaimed());
                assertFalse(checkpoint.exactRemoteCandidateObserved());
            }
            assertEquals(1, fixture.remote.pushes.get());
            assertEquals(1, fixture.remote.creates.get());
            assertEquals(request.candidateCommitSha(), fixture.remote.head(request.sourceBranch()));
            String claimsArchive = "/tmp/vn-t17-claims.dump";
            dump(container, originalName, claimsArchive);
            int writeLoads = fixture.records.writeLoads.get();

            var missing = restored(container, originalDatabase, "_missing", oldArchive);
            var missingContext = withDatabase(fixture.context, missing);
            assertThrows(IllegalStateException.class, () -> ProtectedDeliveryExecutor.open(missingContext, true, false));
            try (var recovery = ProtectedDeliveryExecutor.open(missingContext, false, false)) {
                var error = assertThrows(DeliveryException.class, recovery::run);
                assertEquals(DeliveryException.Kind.UNAVAILABLE, error.kind());
            }
            assertEquals(1, fixture.remote.pushes.get());
            assertEquals(1, fixture.remote.creates.get());

            var claims = restored(container, originalDatabase, "_claims", claimsArchive);
            assertEquals(checkpoint, new JdbcTestProjectDeliveryLedger(claims).find(request.operationId()));
            var claimsContext = withDatabase(fixture.context, claims);
            try (var recovery = ProtectedDeliveryExecutor.open(claimsContext, false, false)) {
                var unknown = recovery.run();
                assertEquals(DeliveryRecord.State.UNKNOWN, unknown.mergeRequest());
                assertTrue(unknown.mrClaimed());
                assertFalse(unknown.exactRemoteCandidateObserved());

                fixture.remote.hideMrs = false;
                var confirmed = recovery.run();
                assertEquals(DeliveryRecord.State.CONFIRMED, confirmed.push());
                assertEquals(DeliveryRecord.State.CONFIRMED, confirmed.mergeRequest());
                assertEquals(request.candidateCommitSha(), confirmed.lastConfirmedPushHead());
                assertEquals(Set.of(1L), confirmed.knownMrIids());
                assertTrue(confirmed.exactRemoteCandidateObserved());
                assertEquals(confirmed, recovery.run());
            }
            assertEquals(checkpoint, new JdbcTestProjectDeliveryLedger(originalDatabase).find(request.operationId()));
            assertEquals(writeLoads, fixture.records.writeLoads.get());
            assertEquals(1, fixture.remote.pushes.get());
            assertEquals(1, fixture.remote.creates.get());
            assertEquals(0, fixture.remote.forbidden.get());
        }
    }

    private static ProtectedDeliveryExecutor.Context withDatabase(ProtectedDeliveryExecutor.Context c,
            PGSimpleDataSource restored) {
        return new ProtectedDeliveryExecutor.Context(c.store(), c.profile(), c.enrollment(), c.credentials(),
                restored, c.authority(), c.channel(), c.origin(), c.clock());
    }

    private static String ownedContainer(PGSimpleDataSource database) throws Exception {
        String id = System.getenv("ASEP_DELIVERY_TEST_CONTAINER_ID");
        assertNotNull(id);
        assertTrue(id.matches("[0-9a-f]{64}"));
        String label = docker(true, "inspect", "--format",
                "{{ index .Config.Labels \"io.github.qhung13.asep.delivery-test-run\" }}", id);
        assertTrue(label.matches("[0-9a-f]{32}"));
        assertEquals("asep_delivery_test_" + label, database.getDatabaseName());
        return id;
    }

    private static void dump(String container, String database, String archive) throws Exception {
        docker(false, "exec", container, "pg_dump", "-U", "postgres", "-Fc", "-f", archive, database);
        docker(false, "exec", container, "pg_restore", "--list", archive);
    }

    private static PGSimpleDataSource restored(String container, PGSimpleDataSource runtime,
            String suffix, String archive) throws Exception {
        String database = runtime.getDatabaseName() + suffix;
        docker(false, "exec", container, "createdb", "-U", "postgres", database);
        docker(false, "exec", container, "pg_restore", "-U", "postgres", "--single-transaction",
                "--exit-on-error", "--dbname", database, archive);
        docker(false, "exec", container, "psql", "-X", "-v", "ON_ERROR_STOP=1", "-U", "postgres", "-d", database,
                "-c", "UPDATE asep_delivery_test_proof.instance SET database_name=current_database()");
        String url = runtime.getURL();
        var restored = DeliveryDatabaseFixture.source(url.substring(0, url.lastIndexOf('/') + 1) + database,
                "asep_delivery_runtime", System.getenv("ASEP_DELIVERY_DB_PASSWORD"));
        DeliveryDatabaseFixture.verifyRuntime(restored);
        return restored;
    }

    private static String docker(boolean capture, String... args) throws Exception {
        var command = new ArrayList<>(List.of("/usr/bin/docker"));
        command.addAll(List.of(args));
        var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().clear();
        if (!capture) builder.redirectOutput(ProcessBuilder.Redirect.DISCARD);
        var process = builder.start();
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "disposable restore command timed out");
            assertEquals(0, process.exitValue(), "disposable restore command failed: " + args[0]);
            return capture ? new String(process.getInputStream().readNBytes(256), StandardCharsets.US_ASCII).strip() : "";
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }
}
