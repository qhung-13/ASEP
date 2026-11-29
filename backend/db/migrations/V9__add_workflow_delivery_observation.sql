-- Sanitized Java-owned read model. Deployment grants a separate read-only
-- login access to this view after enrollment. No credentials or grants here.
CREATE VIEW code_delivery.workflow_delivery_observation AS
SELECT o.run_id, o.operation_id, o.project_id, o.source_branch, o.target_branch,
       o.candidate_commit_sha, o.push_state, o.mr_state, o.residual_race, o.revision,
       CASE WHEN count(m.mr_iid) = 1 THEN min(m.mr_iid) END AS mr_iid
FROM code_delivery.vn_t14_operations o
LEFT JOIN code_delivery.vn_t14_observed_mrs m USING (operation_id)
WHERE o.project_id = 87786140
GROUP BY o.operation_id;

REVOKE ALL ON code_delivery.workflow_delivery_observation FROM PUBLIC;
