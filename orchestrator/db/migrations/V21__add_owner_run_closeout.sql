-- Typed Owner closeout of a stuck run on the append-only transition audit.
-- It adds no table privilege, reactivation, grant, proof or remote-write path.
-- Remote facts stay in delivery_observations/delivery_outcome_inbox unchanged.
DO $$
DECLARE previous text;
BEGIN
    SELECT pg_get_expr(conbin,conrelid) INTO STRICT previous FROM pg_constraint
      WHERE conname='ck_cancel_request_metadata' AND conrelid='orchestration.workflow_transitions'::regclass;
    ALTER TABLE orchestration.workflow_transitions DROP CONSTRAINT ck_cancel_request_metadata;
    EXECUTE 'ALTER TABLE orchestration.workflow_transitions ADD CONSTRAINT ck_cancel_request_metadata CHECK (('
      ||previous||') OR (control_kind IS NOT NULL AND control_kind=''OWNER_CLOSEOUT''
      AND control_operation_id IS NOT NULL AND control_digest_version IS NOT NULL AND control_digest_version=1
      AND control_payload_sha256 IS NOT NULL AND control_payload_sha256 ~ ''^[0-9a-f]{64}$''
      AND control_policy_epoch IS NOT NULL AND control_policy_epoch>0
      AND control_source_fingerprint_sha256 IS NOT NULL AND control_source_fingerprint_sha256 ~ ''^[0-9a-f]{64}$''
      AND evidence_ref IS NOT NULL AND evidence_ref LIKE ''owner-closeout:%''
      AND control_task_id IS NULL AND control_claimant_id IS NULL AND control_lease_epoch IS NULL
      AND control_request_transition_id IS NULL AND control_inventory_sha256 IS NULL AND control_cleanup_sha256 IS NULL
      AND budget_debit=0
      AND ((from_state=''ADMITTED'' AND to_state=''BLOCKED'')
        OR (from_state IN (''INVESTIGATING'',''PLANNING'') AND to_state=''ESCALATED'')
        OR (from_state=''IMPLEMENTING'' AND to_state=''FAILED'')
        OR (from_state=''VERIFYING'' AND to_state=''BLOCKED'')
        OR (from_state=''CANCEL_REQUESTED'' AND to_state=''CANCELLED'')
        OR (from_state=''RECONCILIATION_REQUIRED'' AND to_state=''BLOCKED''))))';
END $$;
