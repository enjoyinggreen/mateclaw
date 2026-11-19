# Wiki Embedding RAG Implementation Plan

> **For agentic workers:** Use `executing-plans` for inline execution; read the
> spec and `tasks.md` together. Human phase/review gates override continuous execution.

**Goal:** Deliver safe oMLX-backed wiki embeddings, hybrid search and authorized cited
answers for native and Copilot employees, without an external reranker.

**Architecture:** Extend existing model settings, vector blobs, wiki jobs and guarded
tools. One trusted-access retrieval pipeline performs keyword/vector fusion and
relation ranking; both runtimes use its bounded reference builder and permitted tools.

**Tech Stack:** Java 21, Spring Boot 4.1.1, Spring AI 2.0.1, MyBatis/Flyway,
Vue 3/TypeScript, JUnit/Mockito and Vitest.

**Spec:** [spec.md](spec.md), embedding-only scope confirmed 2026-10-30.
**Branch/workspace:** Actual branch `feature/copilot_runtime`; user chose the current
checkout, not a worktree. Logical feature metadata remains `002-wiki-embedding-reranker`
for stable links. This revision makes no product changes or live requests.

## Global Constraints

- Retain existing embedding providers; oMLX uses the OpenAI-compatible provider.
- No reranker model type, settings, default key, client, endpoint, calls or quality gate.
- Leave existing skill manifest `knowledge.rerank` and its behavior unchanged.
- Native/Copilot receive authorized text and citation IDs, not vectors or credentials.
- Retain employee instructions, approvals, workspace boundaries and English/Chinese UI.
- No live calls, downloads, migrations on user data, commits, pushes or enablement
  without separate authorization. Earlier setup/diagnostic approval is not release approval.
- T001 setup evidence and frozen corpus remain valid history; the revised design
  requires approval at the next execution checkpoint before T002 begins.

## Review Focus

| Input/failure | Required behavior and owning tasks |
|---|---|
| Same names/dimensions in different vector spaces | T004/T009 reject incompatible vectors |
| Forged KB/agent/workspace or revoked page access | T006/T013/T017 disclose no content or source metadata |
| Denied top hits or related pages | T006 scopes before topK; allowed lower hits remain eligible |
| Cold loading, slow database/filter/excerpt work, late responses | T005/T006/T007 bound response and retained work |
| Source/model edits or interrupted indexing | T009/T011/T024 reject stale writes and resume without duplicates |

## Technical Context

**Project:** Existing backend/web application; no new ML runtime or vector database.
Relational tables keep float32 blobs and job metadata. Migrations cover
`mateclaw-server/src/main/resources/db/migration/{h2,mysql,kingbase}/`;
PostgreSQL shares kingbase. V204/V205 were free at T001; recheck before writing.

**Network:** oMLX runs on the user's Mac. Provider base URL must be backend-reachable,
typically `http://127.0.0.1:8000/v1`; do not use `/v` or an admin dashboard URL.
Docker requires an explicitly configured host-reachable address. Keep credentials
in the existing encrypted provider path; do not infer keyless mode from loopback.

**Evidence:** The user supplied a successful DWQ embedding test screenshot (4096
dimensions). This is not a measured RAG/default/index/latency result. New work remains
unimplemented. T001 baselines: 19 focused server and 5 UI tests passed, with UI
failure-path stderr documented in session evidence. No new baseline run is needed
for this documentation-only revision.

**Fixed limits:** Final topK 1–20; context <=5 deduplicated `(kbId,slug)` hits and
`min(2048,floor(remainingInputTokens*0.20))` estimated tokens including source/framing.
Reserve instructions, current question, tools and bounded history first.
No new admin configurability for these caps. Reductions for remaining budget still apply.

**Performance:** Loaded hybrid-search p95 <2 seconds for <=1,000 pages. One monotonic
3000-ms deadline covers all KB queries, access checks, scans, model calls and reference
construction. Semantic stage <=1800 ms, capped by remaining time with finalization
reserved. Compute authorized keyword fallback within that deadline, not beforehand
as an unbounded prerequisite. Propagate remaining time to DB statement timeouts and
cooperative processing checks; bound workers and cancel/reject late completion.
If no safely authorized results complete, return empty unavailable/reduced-quality,
not confirmed no-match. One active inference per provider, no unbounded queue,
30-second cooldown after timeout; explicit Verify/index budget <=120 seconds.
Client cancellation does not prove remote compute stopped.

**Generation:** A chat-capable model remains separately required for wiki compilation
and native answers. Copilot uses its configured runtime model; embeddings do not generate answers.

## Constitution Check

| Principle | Pre-design | Post-design evidence/gates |
|---|---|---|
| I. Identity/authorization | PASS | Trusted actor/workspace/KB scope; allowed/denied tests T006/T012/T013/T017 |
| II. Human control | PASS | Explicit phase approvals, cancellation and separate live/merge/enablement gates |
| III. Durable execution | PASS | Leased reindex, conditional writes and persisted degradation T009–T011/T018/T024 |
| IV. Stable contracts | PASS | Additive schema/status, legacy tool/preview shape, migration/rollback tests |
| V. Evidence-led quality | PASS | Named RED/GREEN tasks, boundary tests, frozen corpus and T025/T026 evidence |

No constitutional exception. PASS describes design alignment, not completed tests,
security review, performance acceptance or release approval.

## Project Structure and Interfaces

Paths are relative to the repository root; new classes stay in existing packages.

| Area | Files | Responsibility |
|---|---|---|
| Models | `mateclaw-server/src/main/java/vip/mate/llm/model/ModelConfigEntity.java`; `llm/service/{ModelConfigService,ModelProviderService,ModelDiscoveryService}.java` under the same prefix | Nullable embedding family, chat exclusion, selection/cache invalidation |
| Embedding | `mateclaw-server/src/main/java/vip/mate/llm/embedding/EmbeddingModelFactory.java`; `wiki/service/WikiEmbeddingService.java` under the same prefix | Existing adapter plus explicit Qwen3 query formatting and validated responses |
| Retrieval | `mateclaw-server/src/main/java/vip/mate/wiki/service/{HybridRetriever,WikiContextService}.java`; new `WikiEmbeddingIdentity`, `WikiInferenceAdmission`, `WikiRetrievalAccess`, `WikiRetrievalService` in that service package | Identity, admission, trusted retrieval and bounded context |
| Persistence/jobs | `mateclaw-server/src/main/java/vip/mate/wiki/{model,repository,job}/`; new `service/WikiIndexService.java`, `dto/WikiIndexStatus.java`, `job/WikiReindexWorker.java` | Additive provenance, conditional writes, durable status/recovery |
| API/tools | `mateclaw-server/src/main/java/vip/mate/llm/controller/ModelConfigController.java`; `wiki/{controller,tool}/` under the same prefix | Embedding Verify/default, index APIs, compatible preview/tools |
| Runtime/status | `mateclaw-server/src/main/java/vip/mate/agent/{AgentService,AgentGraphBuilder,ChatResultCollector}.java`, `agent/graph/node/ReasoningNode.java`, `channel/web/{AgentStreamAccumulator,ChatStreamTracker}.java`, `workspace/conversation/ConversationService.java` under the same prefix | Native/Copilot reference insertion and durable additive stream status |
| UI | `mateclaw-ui/src/views/Settings/Models/EmbeddingModelsSection.vue`; `views/Wiki/components/{WikiConfigModels,WikiSearchPreview}.vue`, `api/index.ts`, `types/index.ts`, `composables/useChat.ts`, `components/chat/MessageBubble.vue`, `locales/{en-US,zh-CN}.ts` under `mateclaw-ui/src/` | Existing setup UX, safe reindex, bilingual degradation |

`WikiRetrievalService.retrieve(WikiRetrievalRequest) -> WikiRetrievalResult` consumes
trusted `WikiRetrievalAccess`, mode/query/topK and absolute deadline; no user-supplied
identity grants authority. DTOs live in `wiki/dto/`.

`WikiContextService.buildReferenceContext(ChatOrigin origin, String query,
Set<String> allowedTools, int remainingInputTokens, long deadlineNanos) ->
WikiReferenceContext` shares the same deadline. Acknowledgements skip automatic
retrieval; ordinary project recall retains memory precedence; explicit wiki requests
still attempt authorized retrieval even when mixed with project recall.

`WikiIndexService.status(Long kbId) -> WikiIndexStatus`, `enqueue(Long kbId) ->
WikiProcessingJobEntity`, `cancel(Long kbId,Long jobId) -> void`.
`WikiReindexWorker.execute(Long jobId) -> void` reuses persisted jobs and is dispatched
before `WikiProcessingTemplate`, whose final execute path always routes chat.
Lease 30 seconds, heartbeat 10 seconds, max 3 retries and existing default
5-consecutive-failure threshold. Startup/periodic expired-lease reclamation must be
wired into dispatch and tested; a lease method alone does not provide restart recovery.

## Phase 0 — Research

[research.md](research.md) records current code paths, the approved scope reduction,
provider wire evidence and tradeoffs. There are no unresolved design questions.
Exact deployment quality, alternate checkpoint loading and latency remain acceptance
gates, not permission to probe the service now.

## Phase 1 — Design

[data-model.md](data-model.md), [MateClaw contract](contracts/mateclaw-rag.md),
[oMLX contract](contracts/omlx.md) and [quickstart.md](quickstart.md) define entities,
interfaces and verification. Detailed task/test selectors are in [tasks.md](tasks.md).

| Delivery slice | Tasks | Independently verified outcome |
|---|---|---|
| Setup | T001 complete | Tools, user-approved workspace and frozen benchmark; retain evidence |
| Foundations | T002–T006 | Embedding family/provenance, admission and trusted keyword retrieval; semantic candidates require valid identity, no readiness claim before T009 |
| Semantic wiki MVP | T007–T015 | Qwen3 formatting, Verify/default, conditional vector reads/writes, resumable indexing and UI/tool contracts |
| Runtime parity | T016–T019 | Bounded authorized context, correct source framing, persisted status and unsupported-answer guidance |
| Recovery | T024 | Model/source changes and restart verified end to end |
| Acceptance/review | T025–T026 | Quality, latency, citations, dialect upgrades, code/security/performance/constitution gates |

T020–T023 and US2/FR-003/SC-003 are deferred, not prerequisites, not passed.
IDs remain reserved; active task count is 22 (T001–T019, T024–T026).

## Execution and Verification Strategy

Default to inline sequential execution in the user-approved checkout; no agents or
workflows are started by this plan. No active `[P]`/`[SUBAGENT]` task remains.
Pause at every phase boundary and named review gate, including T003 migration review.
Do not silently treat prior T001 approval as approval of this revised design.

Each `[TDD]` task first writes its named behavior tests, runs the selectors expecting
an assertion failure from missing behavior, implements the minimum change, reruns
expecting pass, and refactors without changing behavior. Java selectors:
`env -u MATECLAW_COPILOT_ACCEPTANCE -u DOCKER_HOST mvn -pl mateclaw-server -Dtest=<selectors> test`.
UI selectors: from `mateclaw-ui`, `corepack pnpm exec vitest run <paths>`.
Final `corepack pnpm build` and non-mutating `corepack pnpm exec eslint <changed paths>`.
Install dependencies only after a missing-dependency failure. Commit only when authorized.

Keep T001's frozen 20-question corpus and 1,000-page source recipe byte-identical.
T025 scores >=18/20 top-5 and >=18/20 cited answers per runtime, with >=100 loaded
hybrid searches for p95/total deadline. Historical rerank fields/questions are
reference data, not enabled behavior or current acceptance. Record scope applicability
beside the original approval; never rewrite the frozen source to change scores.

## Complexity Tracking

No constitution violations or new infrastructure required. No full KB export,
dual-index generations, new chunking/document formats, skill rerank changes or
DeepSeek runtime extension.
