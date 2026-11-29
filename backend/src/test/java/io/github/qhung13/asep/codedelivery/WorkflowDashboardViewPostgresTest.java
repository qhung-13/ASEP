package io.github.qhung13.asep.codedelivery;

import java.sql.SQLException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.postgresql.ds.PGSimpleDataSource;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "asep.delivery.postgres", matches = "true")
class WorkflowDashboardViewPostgresTest {
    @Test void observerReadsSanitizedLedgerAndCannotUseOtherSchemaOrChangeEvidence() throws Exception {
        String url = System.getenv("ASEP_DELIVERY_JDBC_URL");
        String nonce = System.getenv("ASEP_DELIVERY_NONCE");
        assertEquals("true", System.getenv("ASEP_DELIVERY_DISPOSABLE"));
        assertNotNull(url);
        assertTrue(url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/asep_delivery_test_[0-9a-f]{32}"));
        assertNotNull(nonce);
        assertTrue(nonce.matches("[0-9a-f]{64}"));
        var observer = source(url, "asep_delivery_observer", "ASEP_DELIVERY_TEST_OBSERVER_PASSWORD");
        var runtime = source(url, "asep_delivery_runtime", "ASEP_DELIVERY_DB_PASSWORD");
        try (var db = observer.getConnection(); var proof = db.prepareStatement("""
                SELECT current_user='asep_delivery_observer' AND database_name=current_database()
                    AND server_started_at=pg_postmaster_start_time() AND nonce=?
                FROM asep_delivery_test_proof.instance WHERE singleton
                """)) {
            proof.setString(1, nonce);
            try (var rows = proof.executeQuery()) {
                assertTrue(rows.next() && rows.getBoolean(1));
                assertFalse(rows.next());
            }
        }
        var request = new TestProjectDeliveryRequest(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 7,
                UUID.randomUUID(), "fixture-policy", 1, "a".repeat(40), "a".repeat(40),
                "b".repeat(40), "c".repeat(40), "d".repeat(64), UUID.randomUUID(), UUID.randomUUID(),
                "e".repeat(64), "f".repeat(64));
        new JdbcTestProjectDeliveryLedger(runtime).admit(request);
        var dashboard = new JdbcWorkflowDashboard(observer::getConnection);
        assertTrue(dashboard.find(UUID.randomUUID(), request.operationId()).isEmpty());
        var view = dashboard.find(request.runId(), request.operationId()).orElseThrow();
        assertEquals(request.candidateCommitSha(), view.candidateSha());
        assertEquals(DeliveryRecord.State.PLANNED, view.branchPush());
        assertFalse(view.observable());
        try (var db = observer.getConnection(); var statement = db.createStatement()) {
            try (var acl = statement.executeQuery("""
                    SELECT has_table_privilege(current_user,'code_delivery.workflow_delivery_observation','SELECT'),
                           has_table_privilege(current_user,'code_delivery.workflow_delivery_observation','UPDATE')
                    """)) {
                assertTrue(acl.next() && acl.getBoolean(1));
                assertFalse(acl.getBoolean(2));
            }
            assertEquals("55000", assertThrows(SQLException.class, () -> statement.execute(
                    "UPDATE code_delivery.workflow_delivery_observation SET revision=0")).getSQLState());
            for (String denied : new String[]{
                    "SELECT request_json FROM code_delivery.vn_t14_operations",
                    "SELECT * FROM code_delivery.vn_t14_callbacks",
                    "SELECT * FROM orchestration.delivery_owner_guard",
                    "UPDATE code_delivery.vn_t14_operations SET revision=0",
                    "INSERT INTO code_delivery.vn_t14_observed_mrs DEFAULT VALUES"}) {
                assertEquals("42501", assertThrows(SQLException.class, () -> statement.execute(denied)).getSQLState(), denied);
            }
        }
    }

    private static PGSimpleDataSource source(String url, String user, String variable) {
        var source = new PGSimpleDataSource();
        source.setUrl(url);
        source.setUser(user);
        source.setPassword(System.getenv(variable));
        source.setConnectTimeout(3);
        source.setSocketTimeout(5);
        return source;
    }
}
