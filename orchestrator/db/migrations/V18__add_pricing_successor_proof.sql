-- Additional purpose for the original pending delivery. The historical review,
-- delivery authorization, outbox, execution deadline and budgets remain intact.
CREATE TABLE orchestration.pricing_successor_proofs (
    operation_id uuid PRIMARY KEY REFERENCES orchestration.delivery_authorizations(operation_id),
    successor_hash text NOT NULL UNIQUE CHECK (successor_hash ~ '^[0-9a-f]{64}$'),
    successor_json jsonb NOT NULL CHECK (jsonb_typeof(successor_json) = 'object'),
    proof_json jsonb NOT NULL CHECK (jsonb_typeof(proof_json) = 'object'),
    accepted_at timestamptz NOT NULL DEFAULT clock_timestamp()
);

-- Owner-reviewed delivery-only window. The run stays on its historical
-- execution policy epoch. Only this pending operation can read the window.
CREATE TABLE orchestration.pricing_successor_windows (
    operation_id uuid PRIMARY KEY REFERENCES orchestration.delivery_authorizations(operation_id),
    original_request_hash text NOT NULL CHECK (original_request_hash ~ '^[0-9a-f]{64}$'),
    policy_epoch bigint NOT NULL CHECK (policy_epoch > 1),
    starts_at timestamptz NOT NULL,
    expires_at timestamptz NOT NULL,
    authorized_by name NOT NULL DEFAULT session_user,
    CHECK (expires_at > starts_at AND expires_at <= starts_at + interval '90 minutes')
);

-- Share only the pricing checkpoint needed to validate this reauthorization.
CREATE VIEW orchestration.pricing_successor_context AS
SELECT a.operation_id,a.request_hash,e.request_json,
       e.continuation_json->>'historicalEvidenceId' AS historical_evidence_id,
       c.request_json AS historical_candidate,c.seal_json AS historical_seal,
       r.state,r.run_id,r.run_version,r.policy_id,r.policy_epoch AS run_policy_epoch,
       p.policy_epoch,p.expires_at AS policy_expires_at
FROM orchestration.delivery_authorizations a
JOIN orchestration.delivery_review_evidence e ON e.evidence_id=a.evidence_id AND e.run_id=a.run_id
JOIN orchestration.workflow_runs r ON r.run_id=a.run_id AND r.policy_id=e.policy_id
JOIN orchestration.delivery_policies p ON p.policy_id=r.policy_id
JOIN orchestration.stage_attempts d ON d.attempt_id=a.delivery_attempt_id AND d.run_id=a.run_id
JOIN orchestration.controlled_candidate_evidence c ON c.evidence_id=(e.continuation_json->>'historicalEvidenceId')::uuid
    AND c.run_id=r.run_id AND c.producer_attempt_id=e.producer_attempt_id
WHERE r.state='DELIVERY_PENDING' AND r.run_version=e.expected_run_version+1
    AND r.policy_id='vn-t16-local-v1' AND r.policy_epoch=e.policy_epoch AND p.enabled
    AND r.gitlab_project_id='87786140' AND r.target_branch='main'
    AND r.repository_base_sha=e.request_json->>'baseSha'
    AND r.observed_target_head_sha=e.request_json->>'expectedTargetSha'
    AND r.source_fingerprint_sha256=c.request_json->>'sourceFingerprint'
    AND c.revoked_at IS NULL AND e.revoked_at IS NULL AND e.request_hash=a.request_hash
    AND d.stage='DELIVERY_PENDING' AND d.state='PENDING';

GRANT SELECT ON orchestration.pricing_successor_context, orchestration.pricing_successor_proofs,
    orchestration.pricing_successor_windows
    TO asep_orch_authority, asep_orch_runtime;
GRANT INSERT (operation_id, successor_hash, successor_json, proof_json)
    ON orchestration.pricing_successor_proofs TO asep_orch_authority;
GRANT INSERT (operation_id, original_request_hash, policy_epoch, starts_at, expires_at)
    ON orchestration.pricing_successor_windows TO asep_orch_authority;
