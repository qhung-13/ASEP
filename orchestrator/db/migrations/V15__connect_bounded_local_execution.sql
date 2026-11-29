-- VN-T16: extend the existing finite profile/reservation mechanism for exactly
-- one protected pricing execution. No policy, approval or delivery is enabled.
ALTER TABLE orchestration.workflow_slice_profiles DROP CONSTRAINT workflow_slice_profiles_scope_prefix_check;
ALTER TABLE orchestration.workflow_slice_profiles ADD CONSTRAINT workflow_slice_profiles_scope_prefix_check
 CHECK(scope_prefix ~ '^synthetic:vn-t10-it-[0-9a-f]{32}$' OR scope_prefix='vn-t16');
ALTER TABLE orchestration.workflow_slice_reservations DROP CONSTRAINT workflow_slice_reservations_tokens_check;
ALTER TABLE orchestration.workflow_slice_reservations ADD CONSTRAINT workflow_slice_reservations_tokens_check
 CHECK(tokens BETWEEN 1 AND 1024);
-- Existing runtime permissions stay unchanged. Evidence still originates only
-- from the separate authority role and uses controlled_candidate_evidence.
