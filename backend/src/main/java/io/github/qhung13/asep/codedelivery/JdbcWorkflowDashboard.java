package io.github.qhung13.asep.codedelivery;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;
import org.springframework.web.server.ResponseStatusException;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

final class JdbcWorkflowDashboard implements WorkflowDashboard.Ledger {
    interface Database { Connection connect() throws SQLException; }
    private final Database database;

    JdbcWorkflowDashboard(Database database) { this.database = database; }

    @Override public Optional<WorkflowDashboard.Delivery> find(UUID run, UUID operation) {
        try (var connection = database.connect();
             var statement = connection.prepareStatement("""
                 SELECT project_id, source_branch, target_branch, candidate_commit_sha,
                        push_state, mr_state, residual_race, revision, mr_iid
                 FROM code_delivery.workflow_delivery_observation WHERE run_id=? AND operation_id=?
                 """)) {
            statement.setQueryTimeout(3);
            statement.setObject(1, run);
            statement.setObject(2, operation);
            try (var rows = statement.executeQuery()) {
                if (!rows.next()) return Optional.empty();
                return Optional.of(new WorkflowDashboard.Delivery(run, operation, rows.getLong("project_id"),
                        rows.getString("source_branch"), rows.getString("target_branch"), rows.getString("candidate_commit_sha"),
                        DeliveryRecord.State.valueOf(rows.getString("push_state")), DeliveryRecord.State.valueOf(rows.getString("mr_state")),
                        rows.getBoolean("residual_race"), rows.getLong("revision"), rows.getObject("mr_iid", Long.class)));
            }
        } catch (SQLException | IllegalArgumentException unavailable) {
            throw new ResponseStatusException(SERVICE_UNAVAILABLE, "Delivery observation unavailable");
        }
    }
}
