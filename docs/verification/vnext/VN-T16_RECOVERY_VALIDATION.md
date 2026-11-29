# VN-T16 recovery validation

Protect the isolated target, its TLS trust, original keys and runtime
principals before migrations. Compare staged artifacts and configuration
against the reviewed manifest. Before applying a migration, require a
protected backup with a verified table of contents and full archive decode.
A decode check establishes archive readability. The [VN-T17 restore drill](VN-T17_REPEATABILITY_CLEANUP_RECOVERY.md)
separately exercised restore and reconciliation.

Preserve completed phases, original deadlines and spent Jira slots. After
an interrupted phase, read the durable run and both ledgers before deciding
whether it can resume. Existing files require a metadata and digest check.
Keep unresolved effects in their existing states and reconcile by GET.

The historical local recovery exercised TLS role separation, migrations,
terminal closeout and READY. Those host observations document prior
verification. The publication branch retains no host-specific commands,
backup, certificate, token, request, approval or live checkpoint values.
