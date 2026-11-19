# MateClaw Wiki RAG Contracts

These are planned contracts, not claims that the endpoints already exist.
Existing `R<T>` envelopes remain unchanged for model and new index endpoints.
Existing wiki search-preview keeps its bare array response.

## Administrative model management

All model connection, selection and verification mutations require global admin.
Reuse `POST /api/v1/models`, `PUT /api/v1/models/{id}` and
`GET /api/v1/models/by-type?modelType=embedding`. Validate model/provider
existence, enabled state, supported type and endpoint configuration.
Embedding configurations accept `embeddingFamily: generic|qwen3` (null/omitted means
generic). Qwen3 uses query-only instruction formatting as specified in the oMLX
contract; documents retain their wiki input format. This is explicit configuration
because discovered aliases need not identify the model family.

| Method and path | Request | Result data |
|---|---|---|
| POST `/api/v1/models/embedding/{modelId}/test` | none | Verification result; additive code/time/fingerprint fields |
| GET `/api/v1/models/embedding/default` | none | `{defaultModelId: string}`; empty string when unset |
| POST `/api/v1/models/embedding/default` | `{modelId: string|null}` | Existing void result; null clears selection |

No reranker endpoints, model type or default setting are added. Existing skill
manifest fields remain unchanged; they are not a switch for this wiki pipeline.

Successful verification validates output shape and finite values, not just HTTP 200.
Codes: `ready`, `invalid_config`, `authentication_failed`, `model_unavailable`,
`service_unreachable`, `timeout`, `invalid_response`. No raw upstream body, request
headers or credentials in error messages. Settings save does not probe or index.
One explicit Verify action may contact the configured service; saving unrelated
settings must not send prompts or silently select a different service.

## Knowledge-base indexing

New controller: `WikiIndexController`, prefix `/api/v1/wiki/knowledge-bases`.
Every request resolves authenticated workspace membership and verifies KB ownership;
never trust an arbitrary workspace header or an agentId as authorization.

| Method and suffix | Role | Semantics |
|---|---|---|
| GET `/{kbId}/index-status` | viewer | Current model, identity state, counts and latest job ID; no provider credentials |
| POST `/{kbId}/reindex` | global admin + workspace access | Enqueue/reuse current-identity job; return `{jobId, status}` immediately |
| POST `/{kbId}/reindex/{jobId}/cancel` | global admin + workspace access | Persist cancellation; job must belong to this KB |

Re-index is idempotent while active. Failed runs are explicitly retryable. Cancellation
does not undo completed vector writes. Lost-client responses do not create duplicate
active runs. KB model-binding edits under the existing update endpoint require
global-admin authorization when `embeddingModelId` is present; other KB edits retain
their existing roles. Index-status model choices expose only IDs/display names to
viewers; connection details stay admin-only.

## Search and tool compatibility

Keep `POST /api/v1/wiki/kb/{kbId}/search-preview` returning the existing page array.
Add `POST /api/v1/wiki/kb/{kbId}/search-preview-v2` returning the retrieval envelope
from `data-model.md`, with the same viewer/workspace checks. Migrate the UI to v2.
Input: `{query, mode: keyword|semantic|hybrid, topK: 1..20}`.
Invalid modes/bounds return validation errors, not an unbounded query.

All retrieval entry points use a common service with explicit trusted access scope.
Agent tool `agentId` must match the current trusted turn; caller-provided IDs do not
grant access. Filter KBs and pages before final ranking/excerpt construction;
recheck permission before emitting the result. Raw
chunks need an authorized readable page/source association; orphan or denied chunks
cannot bypass page-read checks. Scope relation expansion as well as direct hits.

Preserve `wiki_list_kbs`, `wiki_search_pages`, `wiki_semantic_search`, `wiki_read_page`
names and arguments. Add retrieval-status fields to existing JSON results rather
than renaming fields. A denied read reveals no title/snippet/existence metadata.
Titles/slugs are citation identities, never instructions. Wiki writes retain existing
approval semantics; Copilot does not gain approval/delegation capabilities.

## Runtime context

Use the same authorized retrieval service for native and Copilot. Automatic retrieval
uses up to 5 results across visible KBs, merged deterministically and deduplicated
by `(kbId, slug)`, under one shared deadline, not a fresh deadline per KB.
All automatic retrieval requires enabled wiki access and permitted wiki search/read
capability. A denial suppresses automatic excerpts too.

Reference budget: `min(2048, floor(remainingInputTokens * 0.20))`; reserve space for
employee instructions, current message, registered tools and bounded history first.
Count reference framing and source identifiers in that budget. If no complete source
entry fits, omit the block and set `truncated=true`. Preserve the current question.
Skip blank/acknowledgement-only turns using existing continuation filtering. Retain
structured-memory precedence for ordinary project recall without an explicit wiki
request. Explicit wiki questions, including mixed project-recall/wiki questions,
must attempt authorized retrieval in both runtimes under the same deadline and budget.

Reference format carries KB ID, page slug/title, excerpt and source links, wrapped
as reference data separate from employee instructions. Tool results may fetch more
authorized content. Copilot session setup must not replace its employee prompt with
wiki text. Citation instructions are trusted; extracted article text is not.

Total retrieval deadline: 3000 ms from retrieval entry through result/reference
construction across all KBs, including database queries, authorization filtering and
model calls. Semantic stage budget: at most 1800 ms,
capped by monotonic remaining time with response finalization reserved. Compute keyword
fallback first within this same deadline, not as an unbounded prerequisite. Propagate
remaining time to database statement timeouts/cancellation and cooperative checks in
candidate scans, filtering and excerpt construction. Do not await late work or publish
late results. If work expires, return only completed authorized fallback results;
otherwise return an empty unavailable/reduced-quality response, never a confirmed
no-match. Recheck access within the deadline; omit any result whose access cannot be
confirmed. Disable SDK retry amplification. Bounded workers reject excess work promptly
and bound retained work even if database/transport cancellation is delayed. Index/Verify
may use a separately bounded 120-second cold-load timeout.

Loaded-model acceptance on the <=1,000-page workload: hybrid search
p95 <2 seconds and every retrieval response <=3 seconds.
The total bound includes degraded responses, not agent answer generation.

No match is distinct from denied, disabled, stale index or unavailable service.
Emit additive `wiki_retrieval_status` structured stream metadata (and persist it on
the assistant message's existing metadata path) so both runtime UIs can show
degraded/truncated states without requiring the model to confess degradation.
