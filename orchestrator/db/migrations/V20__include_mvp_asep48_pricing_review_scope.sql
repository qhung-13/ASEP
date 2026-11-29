-- Include only the separately enrolled exact MVP issue in the existing review projection.
CREATE OR REPLACE VIEW orchestration.pricing_review_context AS
 SELECT r.run_id,r.state,r.run_version,r.policy_id,r.policy_epoch,r.repository_base_sha,
 r.observed_target_head_sha,r.source_fingerprint_sha256,r.gitlab_project_id,r.target_branch,
 c.evidence_id AS historical_evidence_id,c.producer_attempt_id,c.request_json AS historical_candidate,
 c.request_hash AS historical_request_hash,c.revoked_at AS historical_revoked_at,
 a.attempt_id AS review_attempt_id,a.state AS review_attempt_state,
 t.task_id AS review_task_id,t.status AS review_task_status,t.claimant_id,
 t.lease_epoch,t.lease_expires_at,t.delivery_count,
 (SELECT w.evidence_ref FROM orchestration.workflow_transitions w
  WHERE w.run_id=r.run_id AND w.prior_run_version=r.policy_epoch+3 AND w.from_state='REVIEWING'
  AND w.to_state='REVIEWING' AND w.budget_debit=0) AS policy_window_reference
 FROM orchestration.workflow_runs r
 JOIN orchestration.controlled_candidate_evidence c ON c.run_id=r.run_id
 JOIN orchestration.stage_attempts a ON a.run_id=r.run_id AND a.stage='REVIEWING'
 JOIN orchestration.task_deliveries t ON t.run_id=r.run_id AND t.attempt_id=a.attempt_id AND t.stage='REVIEWING'
 WHERE (r.policy_id='vn-t16-local-v1' OR (r.policy_id='vnext-mvp-pricing-fixture-v1' AND r.policy_epoch=1
 AND r.jira_site_id='00000000-0000-4000-8000-000000001001' AND r.jira_project_id='91002'
 AND r.jira_issue_id='91150' AND r.gitlab_project_id='87786140'))
 AND c.request_json->>'schema'='asep.vn-t16.candidate.v1'
 AND EXISTS(SELECT 1 FROM orchestration.stage_attempts producer JOIN orchestration.task_deliveries pt
 ON pt.run_id=producer.run_id AND pt.attempt_id=producer.attempt_id
 WHERE producer.run_id=r.run_id AND producer.attempt_id=c.producer_attempt_id AND producer.stage='IMPLEMENTING'
 AND producer.state='SUCCEEDED' AND pt.task_id=c.producer_task_id AND pt.status='COMPLETED'
 AND pt.claimant_id='protected-candidate-controller' AND pt.lease_epoch=1);
