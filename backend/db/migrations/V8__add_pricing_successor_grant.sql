-- A single additional approval for an existing unclaimed operation. Original
-- grants, requests, claims and callbacks retain their existing schema/semantics.
CREATE TABLE code_delivery.pricing_successor_grants (
    operation_id uuid PRIMARY KEY REFERENCES code_delivery.vn_t14_operations(operation_id),
    grant_id uuid NOT NULL UNIQUE,
    successor_hash text NOT NULL UNIQUE CHECK (successor_hash ~ '^[0-9a-f]{64}$'),
    original_request_hash text NOT NULL CHECK (original_request_hash ~ '^[0-9a-f]{64}$'),
    ledger_revision bigint NOT NULL CHECK (ledger_revision >= 2),
    issued_by name NOT NULL DEFAULT session_user,
    issued_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    expires_at timestamptz NOT NULL,
    CHECK (expires_at > issued_at AND expires_at <= issued_at + interval '300 seconds'),
    UNIQUE (operation_id, successor_hash)
);

CREATE TABLE code_delivery.pricing_successor_revocations (
    operation_id uuid PRIMARY KEY REFERENCES code_delivery.pricing_successor_grants(operation_id),
    revoked_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    revoked_by name NOT NULL DEFAULT session_user
);

CREATE TABLE code_delivery.pricing_successor_attempts (
    operation_id uuid PRIMARY KEY,
    successor_hash text NOT NULL,
    started_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (operation_id, successor_hash)
        REFERENCES code_delivery.pricing_successor_grants(operation_id, successor_hash)
);

CREATE FUNCTION code_delivery.check_pricing_successor_checkpoint()
RETURNS trigger LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, pg_temp
AS $$
DECLARE
    expected_hash text;
    expected_revision bigint;
BEGIN
    IF TG_TABLE_NAME = 'pricing_successor_grants' THEN
        expected_hash := NEW.original_request_hash;
        expected_revision := NEW.ledger_revision;
    ELSE
        SELECT g.original_request_hash, g.ledger_revision
          INTO STRICT expected_hash, expected_revision
          FROM code_delivery.pricing_successor_grants g
          WHERE g.operation_id = NEW.operation_id AND g.successor_hash = NEW.successor_hash
            AND g.expires_at > clock_timestamp()
            AND NOT EXISTS (SELECT 1 FROM code_delivery.pricing_successor_revocations r
                            WHERE r.operation_id = g.operation_id);
    END IF;
    PERFORM 1 FROM code_delivery.vn_t14_operations o
        WHERE o.operation_id = NEW.operation_id AND o.request_hash = expected_hash
          AND o.revision = expected_revision AND o.push_state = 'PLANNED'
          AND o.mr_state IN ('PLANNED', 'MANUAL_RECONCILIATION_REQUIRED')
          AND NOT o.push_claimed AND NOT o.mr_claimed AND NOT o.residual_race
          AND o.last_confirmed_push_head IS NULL
          AND NOT EXISTS (SELECT 1 FROM code_delivery.vn_t14_observed_mrs m
                          WHERE m.operation_id = o.operation_id)
        FOR UPDATE OF o;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'pricing successor checkpoint changed' USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END $$;

CREATE TRIGGER pricing_successor_grant_checkpoint
BEFORE INSERT ON code_delivery.pricing_successor_grants
FOR EACH ROW EXECUTE FUNCTION code_delivery.check_pricing_successor_checkpoint();

CREATE TRIGGER pricing_successor_attempt_checkpoint
BEFORE INSERT ON code_delivery.pricing_successor_attempts
FOR EACH ROW EXECUTE FUNCTION code_delivery.check_pricing_successor_checkpoint();

REVOKE ALL ON FUNCTION code_delivery.check_pricing_successor_checkpoint() FROM PUBLIC;
GRANT SELECT ON code_delivery.pricing_successor_grants, code_delivery.pricing_successor_revocations,
    code_delivery.pricing_successor_attempts TO asep_delivery_issuer, asep_delivery_runtime;
GRANT INSERT (operation_id, grant_id, successor_hash, original_request_hash, ledger_revision, expires_at)
    ON code_delivery.pricing_successor_grants TO asep_delivery_issuer;
GRANT INSERT (operation_id) ON code_delivery.pricing_successor_revocations TO asep_delivery_issuer;
GRANT INSERT (operation_id, successor_hash) ON code_delivery.pricing_successor_attempts TO asep_delivery_runtime;
