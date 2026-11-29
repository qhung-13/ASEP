-- Retain the original successor window and permit one later, separately
-- authorized collection window for its still-unsent operation.
CREATE TABLE orchestration.pricing_successor_replacement_windows (
    operation_id uuid PRIMARY KEY REFERENCES orchestration.pricing_successor_windows(operation_id),
    starts_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    authorized_by name NOT NULL DEFAULT session_user,
    CHECK (expires_at > starts_at AND expires_at <= starts_at + interval '90 minutes')
);

GRANT SELECT ON orchestration.pricing_successor_replacement_windows TO asep_orch_authority, asep_orch_runtime;
GRANT INSERT (operation_id, starts_at, expires_at)
    ON orchestration.pricing_successor_replacement_windows TO asep_orch_authority;
