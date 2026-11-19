# Validation Guide: oMLX Wiki RAG

This guide describes acceptance after implementation. New endpoints/components/tests
in the plan do not exist yet. This revision makes no calls to oMLX or Copilot.

## Prerequisites

- Java 21/Maven and the existing UI dependencies; use `corepack pnpm` if `pnpm`
  is not on PATH. Do not reinstall dependencies unless a chosen command reports
  missing dependencies.
- A disposable MateClaw database/workspace, global-admin login, a workspace viewer,
  two test employees (native and Copilot), and non-sensitive wiki fixtures.
- A chat-capable model for native answers/wiki document compilation; an embedding
  model is not a chat model. Existing compiled wiki pages can test retrieval
  without recompilation.
- A running oMLX service reachable by the server, sufficient memory for the chosen
  embedding model, and explicit approval before requests. The user's successful
  DWQ/4096-dimensional UI probe proves connectivity only, not default selection,
  index completion, quality or latency.
- Separate approval and configuration for live Copilot turns; feature 001's
  live-acceptance/release gates are not waived by feature 002.

## Automated checks (no live model calls)

From the repository root, after the tests are implemented:

```bash
env -u MATECLAW_COPILOT_ACCEPTANCE -u DOCKER_HOST mvn -pl mateclaw-server \
  -Dtest=EmbeddingModelFactoryRoutingTest,OmlxEmbeddingContractTest,WikiVectorIdentityTest,WikiIndexServiceTest,WikiIndexMigrationTest,WikiRetrievalServiceTest,WikiRuntimeContextParityTest,AgentServiceCopilotTest,WikiContextServiceBudgetTest test

cd mateclaw-ui
corepack pnpm exec vitest run \
  src/views/Settings/Models/__tests__/EmbeddingModelsSection.rag.test.ts \
  src/views/Wiki/__tests__/WikiSearchPreview.rag.test.ts \
  src/views/Wiki/__tests__/WikiConfigModels.indexStatus.test.ts \
  src/composables/__tests__/useChat.wikiRetrieval.test.ts
corepack pnpm build
```

Run non-mutating `corepack pnpm exec eslint` with the changed UI file paths; do not
use `pnpm lint`, which rewrites source. Add the contract/controller/persistence
selectors listed per task when those boundaries are implemented. Expected: targeted
tests pass, no real-provider requests, build/type checks succeed, changed-file lint
has no new errors. These commands have not been run as part of this design.

Migration integration runs must cover clean and pre-upgrade databases on H2 and
disposable MySQL/PostgreSQL. Record unavailable dialect validation as blocked; a
passing H2 test does not establish cross-dialect compatibility.

## Configure oMLX (approved local acceptance only)

Existing UI already supports OpenAI-compatible embedding configuration, Test and
default selection. Explicit family and index lifecycle/status controls below are
planned additions, not instructions to find controls already shipped.

1. In Settings → Models create/configure an OpenAI-compatible provider named oMLX.
   Enter the backend-reachable API URL, e.g. `http://127.0.0.1:8000/v1`, not `/v`
   or the dashboard URL. Supply the service key through the write-only field when
   required. The user's deployment returned 401 without a key; do not disable its
   Require API Key option. Omit credentials only for a genuinely keyless service.
2. Register one embedding model using the exact ID returned by that service.
   Screenshot candidates are `mlx-community/Qwen3-Embedding-8B-4bit-DWQ` and
   `mlx-community/Qwen3-Embedding-8B-mxfp8`. The administrator chooses based on
   available memory and measured quality, not an automatic first-model selection.
3. Select embedding family Qwen3 for these models (including any aliases). Verify,
   then set the embedding default or a KB override. Record measured dimensions.
4. Bind the disposable wiki to each employee, enable permitted wiki read/search tools,
   enqueue re-index and wait for status `complete`. For an empty KB expect
   `not_indexed`, not a stalled spinner.

See [contracts/omlx.md](contracts/omlx.md) for wire paths and
[contracts/mateclaw-rag.md](contracts/mateclaw-rag.md) for MateClaw response/status
contracts. Do not put keys in shell history, screenshots, tracked files or evidence.

## Benchmark preparation (T001, before tuning)

T001 already prepared a human-reviewed frozen 20-question multilingual/paraphrase
corpus, gold pages and 1,000-page source recipe. Preserve revision
`wiki-002-synthetic-v1`, SHA-256
`bbbecadd521b8027daddc9bb79fbde5127cc725ad8b6dc0804ed750a0523b0a5`.
Its separate approval manifest supersedes its internal pending-review label.
Live inference remains separately authorized.

Use the unchanged corpus for SC-002/SC-007 and its source recipe for SC-004.
Historical rerank scoring fields are not applicable (SC-003 deferred); fictional
pages/questions mentioning reranking remain ordinary searchable content, not
instructions to implement or call a reranker. Record this scope applicability beside
the original evidence; do not edit the frozen bytes, questions or gold pages.

## Acceptance matrix

| Scenario | Expected evidence |
|---|---|
| Setup | Admin configures/verifies embedding in <5 minutes with UI only (SC-001) |
| Semantic quality | Frozen 20-question multilingual/paraphrase corpus, gold page per question; >=18/20 targets in top 5 (SC-002) |
| Loaded latency | >=100 loaded hybrid searches across the fixed corpus against 1,000-page fixture; p95 <2s, every retrieval response <=3s including database/filter/excerpt work (SC-004); report hardware/residency; keyword/semantic modes also obey the deadline in compatibility tests |
| Cold loading | Operator explicitly unloads the embedding model; query returns completed fallback or empty unavailable + reduced-quality state within 3s; later searches may regain semantic behavior |
| Service failure | Disconnect oMLX/revoke key/use invalid model in disposable config; controlled authorized fallback or empty unavailable status, distinct from completed no-match; no unhandled error (SC-005) |
| Identity change | Switch between the two embedding configurations; status immediately stale, old identities excluded, retry re-index changes only unfinished items (SC-006) |
| Runtime parity | Ask the same 20 questions of both runtimes; >=18/20 answers per runtime cite the correct authorized page (SC-007) |
| Grounding | Unsupported question is not presented as wiki-sourced; acknowledgement does not inject arbitrary pages |
| Memory/wiki precedence | In both runtimes, ordinary project recall retains memory precedence; explicit wiki requests attempt authorized retrieval, including mixed recall/wiki questions |
| Slow local retrieval | Deterministically delay database queries, filtering and excerpt construction independently: response <=3s, completed authorized fallback only, empty unavailable/reduced-quality response if none complete, no false no-match or late publication; workers remain bounded |
| Isolation | Denied KB/page/agent ID produces no content or source metadata in runtime input or tool/preview response |
| Recovery | Cancel and restart during indexing; no duplicate active job, completed items preserved, failed items retryable, no late stale write |
| Context | Long excerpts truncate/omit within budget, current question retained, citation identities intact |
| Credentials | Inspect redacted response/log fixtures; no saved secret is returned or logged (SC-008) |
| Compatibility | Existing legacy preview array and tool fields still work; no-model installs retain keyword behavior with additive status only |

Search latency excludes agent generation time. A successful embedding Verify or
cold-load fallback alone is not proof that semantic retrieval ever worked.
US2/FR-003/SC-003 are deferred, not passed or required acceptance.

## Evidence and rollback

Record command/test counts, service version, exact model IDs, data-set revision,
model residency, request timings, quality counts and redacted citation examples in
feature execution evidence. Mark unrun live scenarios blocked. No claim of
completion until every active SC is measured or an exception is explicitly approved.

Back up the DB before migration. Keep keyword retrieval available while
repairing/re-indexing embeddings; never compare incompatible old vectors. Do not delete
wiki content or vector columns to recover. Revert to the pre-upgrade application
only with the documented additive-schema compatibility checks.
