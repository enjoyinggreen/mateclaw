# Tasks: oMLX Wiki Embedding RAG

> **Scope reconciled 2026-10-30; revised design/Phase 2 approved.**
> No external reranker work. Preserve T001 evidence, frozen corpus and original IDs.
> T020–T023 are deferred registry entries, not executable checkboxes or prerequisites.

> **For agentic workers:** Use `executing-plans` for inline execution. Read the spec
> and contracts with this file. Task generation does not authorize implementation.

**Input:** [spec.md](spec.md), [plan.md](plan.md), [research.md](research.md),
[data-model.md](data-model.md), [MateClaw contract](contracts/mateclaw-rag.md),
[oMLX contract](contracts/omlx.md), [validation guide](quickstart.md).

**Goal:** Safe oMLX embedding, hybrid wiki retrieval and authorized cited answers for
native and Copilot employees, including bounded automatic excerpts and guarded tools.
**Architecture:** Extend existing model settings, vector blobs and durable wiki jobs;
one trusted retrieval pipeline serves previews, automatic context and tools.
**Stack:** Java 21/Spring Boot/Spring AI/MyBatis/Flyway; Vue 3/TypeScript/Vitest.

## Conventions and Global Constraints

- IDs are stable, not renumbered; active US1 (P1), US3 (P1), US4 (P3). US2 is deferred.
- `[TDD]`: named behavior tests first, assertion-failing RED, minimal implementation,
  passing GREEN and refactor. Record commands/evidence before checking the task.
- `[REVIEW]`: pause for explicit human approval before consumers proceed.
- At each phase boundary, run applicable checks and obtain approval before continuing.
- Paths: `S = mateclaw-server/src/main/java/vip/mate`,
  `J = mateclaw-server/src/test/java/vip/mate`, `U = mateclaw-ui/src`,
  `D = mateclaw-server/src/main/resources/db/migration`. Expand aliases literally.
- Preserve existing providers, authorization, approvals, citations and old contracts.
  No new vector DB, in-process ML, document formats or DeepSeek runtime work.
- No reranker model type/settings/default/client/endpoint, unused no-op stage, or
  changes to the skill manifest's `knowledge.rerank` field.
- Deadlines, admission/cooldown and context caps are fixed implementation limits,
  not new administrator knobs. Existing topK within 1–20 remains supported.
- No live calls, downloads, migrations on user data, commits, pushes or enablement
  without separate authorization; T001 approval is not revised-design approval.
- Actual branch `feature/copilot_runtime`; user approved the current checkout.

## Review Focus

| Failure/input | Owning tasks/outcome |
|---|---|
| Same name/dimensions, different vector space | T004/T009 exclude incompatible vectors |
| Forged actor/workspace/KB or revoked page access | T006/T013/T017 disclose no content/source metadata |
| Denied hits crowd out authorized results | T006 scopes chunks/relation expansion before final topK |
| Cold loading, slow local work, saturation, late response | T005/T006/T007 bound response and retained work |
| Source/model edits, lease loss or restart | T009/T011/T024 reject stale writes and resume idempotently |

## Phase 1: Setup

- [x] T001 [REVIEW] Confirm feature 002 plan/contracts and execution isolation with the user; inspect current branch/dirty state and available migration versions without changing user work. Record approval and any unresolved deployment constraints in execution evidence under the session workspace. Verify Java/Maven and existing UI scripts from `mateclaw-ui/package.json`; do not install dependencies or create product scaffolding.

**Completed benchmark deliverable:** T001's human-approved 20-question multilingual
corpus, gold pages and 1,000-page source recipe remain frozen. Revision
`wiki-002-synthetic-v1`, SHA-256
`bbbecadd521b8027daddc9bb79fbde5127cc725ad8b6dc0804ed750a0523b0a5`.
Approval manifest supersedes internal pending-review metadata. Preserve all bytes;
historical rerank fields are non-applicable and fictional rerank content is ordinary
data. T025 uses the same questions/gold pages for active semantic/citation gates.

**Checkpoint:** T001 remains complete; user approved revised design and Phase 2.

## Phase 2: Foundational — Models, Provenance and Scoped Retrieval

- [x] T002 [TDD] Keep existing model types (including legacy null chat and media types) and add nullable `embeddingFamily=generic|qwen3` (null means generic) in `S/llm/model/ModelConfigEntity.java`; update `S/llm/service/{ModelConfigService,ModelProviderService,ModelDiscoveryService}.java` for family validation, chat/default/failover exclusion of embeddings and cache invalidation. Add family migration V204 under `D/{h2,mysql,kingbase}/`. Extend `J/llm/service/ModelConfigServiceDefaultModelTest.java`; add `ModelConfigRagTypeTest.java` in the same directory: legacy null chat/family, aliases, invalid family and rejecting embedding chat defaults. Verify event-driven client invalidation in `J/llm/embedding/EmbeddingModelFactoryInvalidationTest.java`. No model selection/download.

- [x] T003 [TDD] [REVIEW] Add nullable `embeddingIdentity`/`embeddingSourceHash` (64 hex characters) and `embeddingDimensions` (actual nonzero vector length) to `S/wiki/model/{WikiChunkEntity,WikiPageEntity}.java` and provenance migration V205 in all three `D` trees. Add `J/wiki/service/WikiIndexMigrationTest.java`: clean schema and upgrading existing blob rows on H2; prepare opt-in MySQL/PostgreSQL cases. Preserve legacy columns/job metadata. Human additive migration/rollback design review approved; native dialect validation remains separately gated.

- [x] T004 [TDD] Implement `S/wiki/service/WikiEmbeddingIdentity.java`; extend `WikiEmbeddingService.Resolved` with configuration ID/identity. Hash canonical provider ID, normalized endpoint, exact model name, requested dimensions, input format and family policy, never credentials. Add `J/wiki/service/WikiVectorIdentityTest.java`: endpoint/model/family changes invalidate identity; same names/dimensions do not imply compatibility; null identity is stale; zero/non-finite vectors rejected. Compatibility takes identity, actual dimension and current source hash. Depends on T002/T003.

- [x] T005 [TDD] Add `S/wiki/service/WikiInferenceAdmission.java` for embedding query/Verify/index clients: one active request per provider, no unbounded queue, monotonic full-body deadlines, 30-second timeout cooldown; explicit Verify/index budget <=120 seconds. Add `J/wiki/service/WikiInferenceAdmissionTest.java` with silent/delayed fake transport, saturation and cancellation. Assert prompt control return, no late publication, bounded workers/resources; do not claim remote GPU compute stopped. Do not hold a provider permit while waiting on another request to that provider.

- [ ] T006 [TDD] [REVIEW] Create `S/wiki/service/{WikiRetrievalAccess,WikiRetrievalService}.java` and `S/wiki/dto/{WikiRetrievalRequest,WikiRetrievalResult,WikiReferenceContext}.java`. Implement trusted `retrieve(WikiRetrievalRequest)` with keyword fallback and identity-gated semantic candidates; preserve fusion/relation ranking. Refactor `S/wiki/service/HybridRetriever.java` to scope KB/page/chunk/relation candidates before final topK/excerpts and recheck before output. Apply one 3000-ms deadline across KBs through result/reference construction; keyword fallback also consumes it. Propagate remaining time to DB statement timeouts/cancellation and checks in scans/access/excerpt work, reserving finalization. Semantic work <=1800 ms capped by remaining time; bound workers and never await/publish late results. Add `J/wiki/service/WikiRetrievalServiceTest.java`: forged IDs/workspace, disabled wiki/read/search, page revocation, orphan chunks, denied relation hits, permitted lower hits, no-model keyword/no-match, and independently delayed DB/filter/excerpts. Assert <=3000 ms, only authorized completed fallback, empty unavailable if none completes, no false no-match, bounded workers/no late publication. Review access/deadline contracts. Depends on T004/T005.

**Foundation gate:** T001–T006 pass/reviewed. Keyword-only output is valid before
T009; do not claim semantic readiness. No consumer bypasses trusted scope.

**T006 checkpoint:** Implementation and automated review fixes are verified:
680 affected tests run, 679 passed, 1 opt-in native dialect method skipped.
T006 remains unchecked pending human access/deadline review. Existing controller,
tool and runtime consumers are routed through this foundation in T013/T016–T017;
this checkpoint does not claim their migration or end-to-end semantic readiness.

**Diagnostic contract for T006/T010:** Record sanitized stage/code/cause and affected
KB for retrieval/index failures through existing operational/job logging, scoped to
authorized administrators. Extend their named tests to assert diagnosable metadata
and absence of credentials/raw upstream bodies/denied-page metadata. UI-visible
status and persisted job failure must agree; a timeout is not a completed no-match.

## Phase 3: User Story 1 — Embedding Setup and Semantic Wiki Search (P1 / MVP)

**Independent test:** Configure a fixture oMLX embedding provider, index a disposable
KB and find a gold page with a paraphrase lacking exact keyword overlap.

- [ ] T007 [TDD] [US1] Extend `S/llm/embedding/EmbeddingModelFactory.java` and `S/wiki/service/WikiEmbeddingService.java` for exact IDs and explicit Qwen3 query-only prefix. Add fixtures under `mateclaw-server/src/test/resources/wiki/omlx/`; extend `J/llm/embedding/EmbeddingModelFactoryRoutingTest.java`, add `OmlxEmbeddingContractTest.java` there. Assert `/v1` normalized once, keyless omission and authenticated bearer headers, reordered unique indices, exact output count/equal nonzero finite vectors, leading whitespace, rejected HTTP-200 errors, query prefix once/documents unchanged and legacy providers unchanged. Consume T005 full-body deadlines without retry amplification. Depends on T002/T004/T005/T006.

- [ ] T008 [TDD] [US1] Extend `S/llm/controller/ModelConfigController.java` embedding Verify/default behavior through encrypted provider settings. Invalid explicit KB/default selection never silently changes space; legacy fallback only with no explicit selection. Add `J/llm/controller/EmbeddingManagementContractTest.java`: global-admin mutations, existing `modelType` query/default payloads, sanitized ready/auth/model/network/timeout/invalid-response codes, edit cache/verification invalidation, no indexing during Verify/no inference during Save. Readiness requires successful valid inference, not model-list presence. Depends on T007.

- [ ] T009 [TDD] [US1] Route all page/chunk writers in `S/wiki/service/{WikiEmbeddingService,WikiProcessingService}.java` through provenance-aware conditional writes in `S/wiki/repository/{WikiChunkMapper,WikiPageMapper}.java`. Extend `J/wiki/service/{WikiVectorIdentityTest,WikiEmbeddingVersionCompareTest,WikiEmbeddingCircuitBreakerTest}.java`: complete batches/long segments required, source/model edits reject late writes, failure preserves blobs, comparisons exclude stale identity/dimensions/source hashes. Partial long items never count complete. Depends on T003/T004/T007.

- [ ] T010 [TDD] [US1] Create `S/wiki/service/WikiIndexService.java` and `S/wiki/dto/WikiIndexStatus.java` with `status(Long kbId)`, `enqueue(Long kbId)`, `cancel(Long kbId,Long jobId)`. Reuse `S/wiki/job/{WikiProcessingJobService,WikiJobType}.java` and `S/wiki/repository/WikiProcessingJobMapper.java`; persist versioned metadata, CAS claims and KB-row-locked idempotent enqueue. Add `J/wiki/service/WikiIndexServiceTest.java`: counts, empty `not_indexed`, whitespace skipped, invalid selection, same active job twice, immediate stale status on target/source changes, wrong-job cancellation. Depends on T009.

- [ ] T011 [TDD] [US1] Add `S/wiki/job/WikiReindexWorker.java` with `execute(Long jobId)`, dispatch before chat templates in `S/wiki/job/WikiJobDispatcher.java`, reuse terminal cancellation status/stage. Persist 30-second lease/10-second heartbeat; wire startup/periodic queued/expired-lease reclamation into dispatch with CAS ownership. Maximum 3 retries and existing default 5 consecutive-failure circuit. Add `J/wiki/job/WikiReindexWorkerTest.java`: no chat routing, lease exclusivity, interruption/restart without browser action, cancellation, model supersession, lease-loss write rejection, only unfinished items retried and terminal failure. Depends on T010.

- [ ] T012 [TDD] [US1] Create `S/wiki/controller/WikiIndexController.java` status/reindex/cancel routes; strengthen only `embeddingModelId` mutations in `S/wiki/controller/WikiController.java` to require global admin plus workspace access. Add `J/wiki/controller/WikiIndexControllerTest.java`: viewer status, non-admin denial, cross-workspace access, idempotent jobs/string Snowflake IDs. Other KB edits keep existing roles. Depends on T010/T011.

- [ ] T013 [TDD] [US1] Route `S/wiki/tool/WikiTool.java` read/search/discovery and `S/wiki/controller/WikiRelationController.java` preview through trusted retrieval/access. Preserve tool names/arguments/fields and legacy preview array; add preview-v2 and additive tool status/source fields. Add `J/wiki/tool/WikiToolRetrievalContractTest.java` and `J/wiki/controller/WikiSearchPreviewContractTest.java`: forged identity denied, 1..20/mode validation, no-match distinct from stale/unavailable, denied metadata absent, no-model keyword behavior. Depends on T006/T009.

- [ ] T014 [TDD] [US1] Implement family/Verify/default and index status/reindex/cancel/retry in `U/views/Settings/Models/EmbeddingModelsSection.vue`, `U/views/Wiki/components/{WikiConfigModels,WikiSearchPreview}.vue`, `U/api/index.ts`, `U/types/index.ts`, `U/locales/{en-US,zh-CN}.ts`; use preview-v2. Add `U/views/Settings/Models/__tests__/EmbeddingModelsSection.rag.test.ts` and `U/views/Wiki/__tests__/{WikiConfigModels.indexStatus,WikiSearchPreview.rag}.test.ts`: missing/stale/in-progress/failed/empty, admin controls, exact IDs, model cleared, no echoed secrets and bilingual statuses. Depends on T008/T012/T013.

- [ ] T015 [REVIEW] [US1] Demonstrate US1 with deterministic fixtures; review embedding/permission/schema evidence against FR-001–002,004–009,011–016,019 in `specs/002-wiki-embedding-reranker/spec.md`. Record actual semantic accuracy/setup time as unverified until T025 in the execution ledger. Pause for approval before runtime integration. Depends on T007–T014.

**Checkpoint:** Semantic wiki MVP reviewed; real-provider and Copilot acceptance remain
separate. No reranking prerequisite.

## Phase 4: User Story 3 — Native and Copilot Cited Wiki Answers (P1)

**Independent test:** Capture fake native/Copilot input for an authorized question;
both receive bounded sources and preserve trusted instructions.

- [ ] T016 [TDD] [US3] Implement `S/wiki/service/WikiContextService.java` method `buildReferenceContext(ChatOrigin origin,String query,Set<String> allowedTools,int remainingInputTokens,long deadlineNanos) -> WikiReferenceContext` using T006. Merge <=5 visible-KB results by `(kbId,slug)` in one deadline including construction; budget framing/excerpts/IDs to `min(2048,floor(remainingInputTokens*0.20))`. Extend `J/wiki/service/WikiContextServiceBudgetTest.java`, add `WikiRuntimeContextParityTest.java` there: omit/truncate if no complete entry, preserve question, skip acknowledgements, ordinary recall memory precedence, explicit/mixed wiki requests attempt retrieval, no denied metadata/credentials/vectors, article instructions remain reference text. Depends on T015.

- [ ] T017 [TDD] [US3] Integrate T016 into `S/agent/{AgentService,AgentGraphBuilder}.java` and `S/agent/graph/node/ReasoningNode.java`; keep Copilot tools through its guarded bridge. Extend `J/agent/AgentServiceCopilotTest.java` and `J/agent/runtime/copilot/CopilotToolIsolationIntegrationTest.java`: automatic excerpts plus permitted tools, saved prompt unchanged, instructions/history/tools/current-input reserved first, denial suppresses context and source citations actionable. Add grounded-answer prompt/fixture checks for unsupported questions and absent authorized evidence: do not claim wiki support; report limitation or request clarification. No real CLI/service. Depends on T016.

- [ ] T018 [TDD] [US3] Carry `wiki_retrieval_status` through `S/agent/AgentService.java` nested `StreamDelta`, `S/channel/web/{AgentStreamAccumulator,ChatStreamTracker}.java`, `S/agent/ChatResultCollector.java`, `S/workspace/conversation/ConversationService.java`; persist assistant metadata. Update `U/composables/useChat.ts`, `U/components/chat/MessageBubble.vue`, types/API/locales. Extend `J/workspace/conversation/CopilotTurnPersistenceTest.java`; add `U/composables/__tests__/useChat.wikiRetrieval.test.ts`: reduced-quality/truncated survives completion/reload/reconnect in both runtimes independently of model warnings. Depends on T017.

- [ ] T019 [REVIEW] [US3] Review parity/permissions/budgets/persistence/citations against FR-010,017–019 and SC-007–008 in `specs/002-wiki-embedding-reranker/spec.md`; record execution evidence. Approve automatic disclosure scope before live tests. No Copilot approval/delegation/extra tools. Depends on T018.

## Phase 5: User Story 2 — Deferred Registry (not executable)

| Reserved ID | Deferred work |
|---|---|
| T020 | External reranker client/protocol/verification |
| T021 | Reranker model settings/default/UI |
| T022 | Model-backed candidate scoring/reordering |
| T023 | Reranker-specific review/acceptance preparation |

No checkboxes, dependencies or active acceptance gates. US2/FR-003/SC-003 are deferred,
not complete. Reactivation needs a separate scope decision and reanalysis.

## Phase 6: User Story 4 — Model Switch and Index Repair (P3)

**Independent test:** Change provider/model/family during paused reindex, restart and
retry; only current-compatible vectors are compared/published.

- [ ] T024 [TDD] [US4] Complete cross-component recovery in `J/wiki/service/WikiIndexServiceTest.java`, `J/wiki/job/WikiReindexWorkerTest.java`, `J/wiki/service/WikiVectorIdentityTest.java`, `U/views/Wiki/__tests__/WikiConfigModels.indexStatus.test.ts`. Verify setting/binding/model deletion stales immediately, source edits/lease loss reject writes, failures preserve keyword availability, retry skips valid items, persisted counts reconcile and cancel preserves completed writes. Fix coupled defects in `S/wiki/service/{WikiEmbeddingService,WikiIndexService}.java` and worker/mappers only as needed. Depends on T009–T014; run after US3 review in default serial execution.

**Checkpoint:** Recovery safety tests and explicit retry reviewed without deleting
content/blobs. Retain the original phase numbering for progress compatibility.

## Phase 7: Polish, Acceptance and Release Review

**Benchmark gate:** Frozen corpus unchanged; SC-003 scoring and former rerank
off/on/overhead comparisons are not applicable. Score SC-002/SC-007 on the original
20 questions and SC-004 on the 1,000-page recipe; record model/hardware/residency.

- [ ] T025 [REVIEW] After separate authorization of services/accounts, prompts, model IDs and disposable data, execute `specs/002-wiki-embedding-reranker/quickstart.md`: exact service IDs/chosen embedding inference, UI setup <5 minutes, frozen corpus >=18/20 top-5, >=100 loaded hybrid searches on 1,000 pages with p95 <2s and every total retrieval <=3s including DB/filter/excerpts; cold fallback <=3s, controlled outages, model switch and >=18/20 correctly cited answers per runtime. Exercise unsupported/ordinary-recall/explicit/mixed wiki questions and all 3 retrieval modes' deadline/compatibility. Record SC-001–002,004–008; exclude answer generation from retrieval timing. Unapproved/unrun scenarios remain blocked, never passed. Depends on T019/T024.

- [ ] T026 [REVIEW] Run final targeted Maven/UI/contract/persistence gates from `specs/002-wiki-embedding-reranker/quickstart.md`, UI build and non-mutating changed-file ESLint. Complete code/security/performance/constitution reviews, supported disposable dialect clean/upgrade/rollback compatibility and legacy preview/tools/no-model checks. Record outputs/RED-GREEN/baseline limitations in execution evidence; reconcile tasks/quickstart/progress with observed results. Explicit approval required for merge/commit/push/enablement. Unresolved active SC/dialect/live-provider gates block release claims. Depends on all active implementation tasks and T025 passed or documented blocked; review may proceed when acceptance is blocked, but release cannot.

## Dependencies and Execution Order

| Task | Actual prerequisites |
|---|---|
| T001 | None |
| T002, T003, T005 | T001 and revised-design/phase-2 approval |
| T004 | T002, T003 |
| T006 | T004, T005 |
| T007 | T002, T004, T005, T006 |
| T008 | T007 |
| T009 | T003, T004, T007 |
| T010 | T009 |
| T011 | T010 |
| T012 | T010, T011 |
| T013 | T006, T009 |
| T014 | T008, T012, T013 |
| T015 | T007–T014 |
| T016 | T015 |
| T017 | T016 |
| T018 | T017 |
| T019 | T018 |
| T024 | T009–T014; default serial phase follows T019 |
| T025 | T019, T024; separate live authorization |
| T026 | All active implementation tasks; T025 passed or documented blocked |

Default serial flow: foundations -> semantic MVP -> runtime parity -> recovery ->
acceptance/review. US4 invariants are implemented early because unsafe indexes cannot
be deferred; T024 verifies their end-to-end journey.

**Parallel opportunities:** None marked `[P]`/`[SUBAGENT]` in the revised scope.
US1 model/controller/index tasks share files; serialize. US3 context/runtime/status
tasks form a chain; serialize. US4 shares those tests; run after US3 review.
Do not launch agents/workflows automatically.

**MVP strategy:** T001–T015 first, independently demonstrating authorized semantic
wiki setup/search; then US3 and recovery. T001 is setup evidence, not shipped behavior.

## Verification Commands

For each `[TDD]` Java task, run its named selectors together from root:
`env -u MATECLAW_COPILOT_ACCEPTANCE -u DOCKER_HOST mvn -pl mateclaw-server -Dtest=<comma-separated test classes> test`.
RED must be an assertion for missing behavior, not an unrelated environment error.
Run named UI paths from `mateclaw-ui`:
`corepack pnpm exec vitest run <paths>`. Refactor without behavior changes.
Do not install tooling until validation reports a missing dependency.
Final build: `corepack pnpm build`; lint: `corepack pnpm exec eslint <changed paths>`,
not mutating `pnpm lint`. Live/DB acceptance only in explicitly approved environments.

## Active Requirement and Outcome Coverage

| Requirement | Implementing tasks |
|---|---|
| FR-001 | T002, T007, T008, T014 |
| FR-002 | T007, T008 |
| FR-004 | T008, T010, T012, T014 |
| FR-005 | T009–T012, T014 |
| FR-006 | T006, T013 |
| FR-007 | T005, T006, T013, T018 |
| FR-008 | T003, T004, T009, T024 |
| FR-009 | T009–T012, T024 |
| FR-010 | T013, T016–T019 |
| FR-011 | T008, T014, T026 |
| FR-012 | T014, T018 |
| FR-013 | T010–T014, T018 |
| FR-014 | T006, T013, T026 |
| FR-015 | T007, T008 |
| FR-016 | T005–T008 |
| FR-017 | T016, T017 |
| FR-018 | T013, T016, T017 |
| FR-019 | T006, T012, T013, T016, T017 |
| SC-001 | T008, T014, T025 |
| SC-002 | T006, T009, T013, T025 |
| SC-004 | T005, T006, T025 |
| SC-005 | T005, T013, T018, T025 |
| SC-006 | T004, T009–T011, T024, T025 |
| SC-007 | T016–T019, T025 |
| SC-008 | T007, T008, T014, T017, T025, T026 |

| Deferred ID | Disposition |
|---|---|
| FR-003 | No active implementing tasks; corresponds to reserved T020/T021 |
| SC-003 | No active acceptance gate; corresponds to reserved T022/T023 |

## Completion Rules

22 active tasks: 5 complete (T001–T005), 17 remaining; 4 deferred IDs outside that denominator.
All checkboxes retain stable IDs; US1 has 9 tasks, US3 4, US4 1, shared/setup 6,
acceptance/review 2. Check only with deliverable/test/review evidence. This revision
completes no implementation task. Feature 001's blocked T043/T045 remain independent.
Prior commit or live-probe authorization does not carry forward.
