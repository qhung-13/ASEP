package io.github.qhung13.asep.codedelivery;

import io.github.qhung13.asep.integration.GitLabTestProjectReader.Inspection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;
import javax.sql.DataSource;
import static io.github.qhung13.asep.codedelivery.TestProjectDeliveryGate.*;

/** Java authority for the additional human decision and its one-shot execution marker. */
final class JdbcPricingSuccessor {
    private final DataSource database;
    private final String ownerPrincipal;
    private final Clock clock;

    JdbcPricingSuccessor(DataSource database, String ownerPrincipal, Clock clock) {
        this.database = database;
        this.ownerPrincipal = ownerPrincipal;
        this.clock = clock;
    }

    void approve(PricingDeliverySuccessor successor, String confirmation) {
        successor.requireCurrent(clock);
        if (!("APPROVE " + successor.bodyHash()).equals(confirmation)) throw ProtectedDeliveryRuntime.denied();
        var request = successor.request();
        try (var db = database.getConnection(); var statement = db.prepareStatement("""
                INSERT INTO code_delivery.pricing_successor_grants
                    (operation_id,grant_id,successor_hash,original_request_hash,ledger_revision,expires_at)
                SELECT ?,?,?,?,?,? WHERE session_user::text=?
                """)) {
            statement.setObject(1, request.operationId());
            statement.setObject(2, request.ownerGrantId());
            statement.setString(3, successor.bodyHash());
            statement.setString(4, successor.originalRequestHash());
            statement.setLong(5, successor.ledgerRevision());
            statement.setObject(6, OffsetDateTime.ofInstant(successor.expiresAt(), ZoneOffset.UTC));
            statement.setString(7, ownerPrincipal);
            if (statement.executeUpdate() != 1) throw ProtectedDeliveryRuntime.denied();
        } catch (SQLException failed) {
            throw ProtectedDeliveryRuntime.denied();
        }
    }

    void start(PricingDeliverySuccessor successor) {
        successor.requireCurrent(clock);
        try (var db = database.getConnection(); var statement = db.prepareStatement("""
                INSERT INTO code_delivery.pricing_successor_attempts(operation_id,successor_hash)
                VALUES (?,?)
                """)) {
            statement.setObject(1, successor.request().operationId());
            statement.setString(2, successor.bodyHash());
            if (statement.executeUpdate() != 1) throw ProtectedDeliveryRuntime.denied();
        } catch (SQLException failed) {
            throw ProtectedDeliveryRuntime.denied();
        }
    }

    String callbackSuccessor(TestProjectDeliveryRecord.Callback callback) {
        try (var db = database.getConnection(); var statement = db.prepareStatement("""
                SELECT a.successor_hash FROM code_delivery.pricing_successor_attempts a
                JOIN code_delivery.pricing_successor_grants g USING(operation_id,successor_hash)
                WHERE a.operation_id=? AND g.original_request_hash=? AND g.ledger_revision<?
                """)) {
            statement.setObject(1, callback.operationId());
            statement.setString(2, callback.requestHash());
            statement.setLong(3, callback.revision());
            try (var row = statement.executeQuery()) {
                return row.next() ? row.getString(1) : null;
            }
        } catch (SQLException failed) {
            throw ProtectedDeliveryRuntime.denied();
        }
    }

    Evidence verify(PricingDeliverySuccessor successor, TestProjectDeliveryRequest request,
            Inspection inspection, TrustedEvidenceVerifier currentPolicy) {
        if (!successor.request().equals(request)) return new Evidence(Set.of(), null);
        successor.requireCurrent(clock);
        try (var db = database.getConnection(); var statement = db.prepareStatement("""
                SELECT 1 FROM code_delivery.pricing_successor_grants g
                  WHERE g.operation_id=? AND g.grant_id=? AND g.successor_hash=? AND g.issued_by::text=?
                    AND g.issued_at<=clock_timestamp() AND g.expires_at>clock_timestamp()
                    AND NOT EXISTS (SELECT 1 FROM code_delivery.pricing_successor_revocations r
                                    WHERE r.operation_id=g.operation_id)
                """)) {
            statement.setObject(1, request.operationId());
            statement.setObject(2, request.ownerGrantId());
            statement.setString(3, successor.bodyHash());
            statement.setString(4, ownerPrincipal);
            try (var row = statement.executeQuery()) {
                if (!row.next()) return new Evidence(Set.of(), null);
            }
        } catch (SQLException failed) {
            return new Evidence(Set.of(), null);
        }
        var policy = currentPolicy.verify(request, inspection);
        if (policy == null || policy.ownerGrant() != null || !policy.verified().equals(Set.of(Requirement.CURRENT_POLICY))) {
            return new Evidence(Set.of(), null);
        }
        var grant = new OwnerGrant(request.ownerGrantId(), request.operationId(), request.bodyHash(),
                request.projectId(), "qhung-13/asep-m01-sandbox", request.sourceBranch(), request.targetBranch());
        return new Evidence(Set.of(Requirement.OWNER_WRITE_AUTHORIZATION, Requirement.CURRENT_POLICY), grant);
    }
}
