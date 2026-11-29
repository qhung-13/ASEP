import { headers } from "next/headers";
import styles from "./workflow.module.css";

export const dynamic = "force-dynamic";

const shaFormat = /^[0-9a-f]{40}$/;
const runFormat = /^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;
const pipelineLabels = {
  PENDING: "Pending",
  FAILED: "Failed",
  PASSED: "Passed",
  NO_PIPELINE: "No pipeline",
};
type PipelineStatus = keyof typeof pipelineLabels;
type DeliveryView = {
  delivery: {
    runId: string;
    operationId: string;
    projectId: number;
    candidateSha: string;
    branchPush: string;
    draftMr: string;
    revision: number;
    mrIid: number | null;
  };
  ci?: {
    status?: string;
    pipelineId?: string | null;
    candidateSha?: string | null;
    observedAt?: string | null;
  };
  humanMerge?: string;
};

const deliveryLabels: Record<string, string> = {
  NOT_VERIFIED: "Not verified",
  PLANNED: "Planned",
  IN_PROGRESS: "In progress",
  CONFIRMED: "Confirmed",
  BLOCKED: "Blocked",
  UNKNOWN: "Unknown",
  MANUAL_RECONCILIATION_REQUIRED: "Reconciliation required",
};

function observeCi(view: DeliveryView) {
  const ci = view.ci;
  if (
    !ci ||
    !ci.status ||
    !Object.hasOwn(pipelineLabels, ci.status) ||
    ci.candidateSha !== view.delivery.candidateSha ||
    !ci.observedAt ||
    !Number.isFinite(Date.parse(ci.observedAt)) ||
    (ci.status === "NO_PIPELINE"
      ? ci.pipelineId !== null
      : typeof ci.pipelineId !== "string" || !/^[1-9][0-9]{0,18}$/.test(ci.pipelineId))
  ) {
    return { label: "Not verified" };
  }
  return {
    label: pipelineLabels[ci.status as PipelineStatus],
    id: ci.pipelineId,
    observedAt: ci.observedAt,
  };
}

function backendUrl(run: string) {
  const configured = new URL(process.env.ASEP_WORKFLOW_BACKEND_ORIGIN ?? "http://127.0.0.1:8080");
  const trusted = configured.protocol === "https:" ||
    (configured.protocol === "http:" && configured.hostname === "127.0.0.1");
  if (!trusted || configured.username || configured.password || configured.search ||
      configured.hash || configured.pathname !== "/") throw new Error("Invalid backend origin");
  return new URL(`/api/vnext/workflows/${run}`, configured);
}

async function read(run: string): Promise<DeliveryView | undefined> {
  const authorization = (await headers()).get("authorization");
  if (!runFormat.test(run) || !authorization?.startsWith("Bearer ")) return;
  try {
    const response = await fetch(backendUrl(run), {
      headers: { Authorization: authorization },
      cache: "no-store",
      redirect: "error",
      signal: AbortSignal.timeout(15_000),
    });
    if (!response.ok) return;
    const view: DeliveryView = await response.json();
    if (view.delivery?.runId === run && shaFormat.test(view.delivery.candidateSha)) return view;
  } catch {
    // Backend authentication and observations can be unavailable independently.
  }
}

export default async function WorkflowPage({ params }: { params: Promise<{ run: string }> }) {
  const { run } = await params;
  const view = await read(run);
  if (!view) {
    return (
      <main className={styles.page}>
        <h1>Workflow delivery</h1>
        <p>Workflow unavailable. Open this page from an authenticated Owner session.</p>
      </main>
    );
  }

  const { delivery, humanMerge } = view;
  const ci = observeCi(view);
  const mergeLabel = humanMerge === "MERGED" ? "Merged"
    : humanMerge === "NOT_MERGED" ? "Not merged" : "Not verified";
  return (
    <main className={styles.page}>
      <header>
        <h1>Workflow delivery</h1>
        <dl className={styles.identity}>
          <dt>Run</dt><dd><code>{run}</code></dd>
          <dt>Candidate</dt><dd><code>{delivery.candidateSha}</code></dd>
          <dt>Delivery ledger revision</dt><dd>{delivery.revision}</dd>
        </dl>
      </header>
      <section aria-label="Delivery and CI outcomes" className={styles.outcomes}>
        <article><h2>Branch push</h2><p>{deliveryLabels[delivery.branchPush] ?? "Not verified"}</p></article>
        <article><h2>Draft merge request</h2>
          <p>{deliveryLabels[delivery.draftMr] ?? "Not verified"}</p>
          {delivery.draftMr === "CONFIRMED" && delivery.mrIid && <p>GitLab !{delivery.mrIid}</p>}
        </article>
        <article><h2>CI</h2><p>{ci.label}</p>
          {ci.id && <p>Pipeline #{ci.id}</p>}
          {ci.observedAt && <p>Observed <time dateTime={ci.observedAt}>{ci.observedAt}</time></p>}
        </article>
        <article><h2>Human merge</h2><p>{mergeLabel}</p></article>
      </section>
    </main>
  );
}
