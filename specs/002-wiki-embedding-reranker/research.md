# Research: oMLX-backed Wiki RAG

Date: 2026-10-30. Revised for embedding-only scope. This planning revision makes no
live requests. Earlier user-supplied connectivity evidence is distinguished below.

## 1. Extend existing model management

**Decision:** Reuse provider/model tables and settings UI, retaining `chat|embedding`
types. Add explicit embedding family, not a reranker model type. Reuse
OpenAI-compatible embedding support for oMLX.

**Evidence:** `llm/embedding/EmbeddingModelFactory.java` already normalizes `/v1`,
supports `requireApiKey=false`, omits Authorization for keyless compatible providers
and caches by configuration ID. `ModelConfigController` already has embedding
verification/default/type endpoints. `WikiEmbeddingService.resolveForKb` already
supports KB override, system default, then first enabled embedding model.

**Rationale:** Existing settings and credentials are sufficient; the missing work is
verified selection/status and safe identity/lifecycle behavior.

**Alternatives considered:** New oMLX-only settings page (duplicates existing
providers); in-process models (outside agreed scope); dummy API keys (incorrect for
keyless services). Keep legacy first-enabled resolution only when no explicit
binding/default exists. Explicit invalid or unreachable selection must not silently
choose another embedding model.

## 2. Fix vector-space compatibility before relying on semantic retrieval

**Decision:** Persist full vector provenance and compare only compatible current
vectors; re-index items incrementally without wiping content.

**Evidence:** Current chunk/page fields record model name and input-format version,
not provider/endpoint identity. `HybridRetriever.semanticSearch` and `searchChunks`
iterate stored vectors without matching that provenance before cosine comparison.
`WikiEmbeddingService` already re-embeds missing/mismatched model names and has a
consecutive-failure threshold, but its long-text fallback can average only successful
segments. A failed segment must instead leave that item pending.

**Rationale:** Two configurations can share a name/dimension but use incompatible
spaces. Candidate retrieval must not compare incompatible vectors or lose indexing state.

**Alternatives considered:** Full dual-generation vector tables (unnecessary for
keyword availability); destructive clear-and-rebuild (breaks recovery); model name
alone (insufficient). Add nullable provenance to existing blobs and use conditional
writes. Partial new-index semantic results plus keyword coverage preserve availability.

## 3. Reuse jobs without depending on chat routing

**Decision:** Add `reindex` processing jobs and a dedicated `WikiReindexWorker`;
dispatch them before chat-processing templates. Persist progress and lease state.

**Evidence:** `WikiJobDispatcher` maps three known job types to templates.
`WikiProcessingTemplate.execute` is final and always selects a chat model through
`WikiModelRoutingService`. `WikiProcessingJobEntity` already provides durable status,
timestamps, retry/error fields and `metaJson`.

**Rationale:** Re-indexing must work without configuring a chat provider and must
recover from interruption. Wire a startup/periodic scan of eligible queued/expired
jobs through the dispatcher; CAS claims prevent duplicate workers. A separate worker
can reuse persistence without changing the semantics of existing ingest templates.

**Alternatives considered:** Subclassing the final chat-routing template (incorrect);
only an in-memory async task (not restart-safe); a second job table (duplicates state).

## 4. One permission-scoped retrieval pipeline

**Decision:** Introduce a shared retrieval service carrying trusted access, deadline
and status; route wiki context, tools and preview through it. Authorize candidates
before final ranking and before any response or context text is built.

**Evidence:** Existing hybrid retrieval fuses keyword/semantic hits, expands relations
and truncates to final topK. `WikiTool.wiki_search_pages` applies page-type filtering
after retrieval; `WikiContextService` does not use that same tool-level filter.
Knowledge-base services have visibility helpers and tools already expose
`wiki_list_kbs`, `wiki_search_pages`, `wiki_semantic_search`, `wiki_read_page`.

**Rationale:** Filtering only after topK can underfill legitimate results, and simply
reusing a context string builder is not enough to prove identical access controls.
Returned snippets, citation metadata and context must exclude denied pages.

**Alternatives considered:** Separate Copilot RAG implementation (policy/quality
drift); widening tool access (unnecessary authority); filtering only displayed
results (too late). This is a boundary-design finding, not a completed vulnerability
audit or evidence of live unauthorized access.

## 5. Automatic reference context plus tools

**Decision:** Native and Copilot use the same bounded reference builder; retain
existing tool policy, reference-data framing and citation behavior.

**Evidence:** Native `AgentGraphBuilder` uses `buildWikiContext`, and `ReasoningNode`
uses per-question `buildRelevantContext`. Copilot's `AgentService.copilotStructuredStream`
instead uses the raw employee system prompt plus lifecycle memory and
`RuntimeConversationHistory`; `CopilotSdkClient` already registers filtered tools
through `CopilotToolBridge` and `ToolExecutionExecutor`.

**Rationale:** The user approved automatic excerpts plus tools. Copilot needs source
text and identities, not embeddings, entire KB exports or oMLX credentials.
Preserve current acknowledgement filtering and structured-memory precedence for
ordinary project recall. Per the user's clarification, explicit wiki requests must
attempt authorized retrieval even when combined with project recall.

**Alternatives considered:** Tools-only (user rejected); full KB in prompt (privacy
and context cost); wiki article text as system instructions (wrong trust boundary).

## 6. Deadlines, degradation and quality evidence

**Decision:** Compute keyword results within one end-to-end 3000-ms deadline covering
database queries, authorization filtering, embedding calls and excerpt
construction. Propagate remaining time to database timeouts/cancellation and cooperative
processing checks, reserve response finalization, and reject late results. Return
completed authorized fallback or an empty unavailable/reduced-quality response, not
false no-match. Emit structured status independent of generated answer text. Use
bounded admission/workers, not merely `Future.get(timeout)` on unlimited workers.

**Rationale:** User chose fallback during cold loading. Loaded performance and
quality improvements remain measured acceptance gates, not guarantees derived from
choosing a particular model. A verify request can have a longer 120-second bound;
search calls must not inherit that timeout or retry multiplication.

**Alternatives considered:** Block until load finishes (user rejected); declare
embedding ready from model-list presence (not a successful inference); model-only
degradation warning (not reliable or durable).

## 7. Decisions left to configuration, not unresolved requirements

- The user supplied a successful UI probe of the DWQ embedding model with 4096
  dimensions after correcting `/v` to `/v1`. It does not prove a default was set,
  vectors were indexed, Qwen3 query formatting is correct or RAG acceptance passed.
  The mxfp8 alternative remains unverified; neither model is auto-selected by planning.
- Server network reachability determines whether `127.0.0.1:8000` is appropriate.
  Container support uses a configured host-reachable address, not silent rewriting.
- Exact service version and loaded memory budget are recorded during opt-in
  acceptance. No model download, local inference or cloud request is authorized here.
- Protocol contract and source-version evidence are recorded in
  [contracts/omlx.md](contracts/omlx.md).

## 8. Public oMLX contract verification

**Decision:** Target the public-source `/v1/embeddings` OpenAI-format contract at
v0.7.3rc1, commit
`e75905bc95f78f1f2d98ed2bb7a4396d371326b3`; use exact discovered inference IDs.

**Rationale:** Dashboard repository labels are not necessarily model route IDs.
Qwen3 embeddings need query instruction formatting client-side. Leading embedding
keepalives and 200 error bodies require full-body/schema validation. Client timeouts
alone cannot establish remote GPU resource cleanup. Public-source links and fixtures
are specified in the provider contract.

**Alternatives considered:** Assuming HF repo labels are inference IDs (not guaranteed);
unbounded cold-load waits (contradicts approved fallback); inferring quantized model
support from dashboard presence (unverified). The DWQ screenshot establishes a
connectivity test only; alternate checkpoint compatibility and the chosen model's
quality/latency remain opt-in acceptance evidence, not unresolved interface design.

## 9. Deferred reranking and existing skill field

**Decision:** No external wiki reranker in this release. Preserve
`SkillManifest.KnowledgeBinding.rerank` and the matching UI type unchanged; do not
repurpose that field as a global wiki setting.

**Evidence:** The parser stores `rerank`, but `WikiSkillWrapperToolFactory.doSearch`
passes only KB/query/mode/topK to `HybridRetriever.search`. The retriever implements
keyword/semantic fusion and relation boost, not a model-backed reranking call.
This trace does not justify wiring skill rerank behavior into embedding-only work.

**Rationale:** The user explicitly deferred oMLX candidate scoring/reordering.
US2/FR-003/SC-003 and T020–T023 are historical reserved IDs, not current gates.
The frozen corpus remains unchanged even where its fictional text mentions ranking.

**Alternatives considered:** Silently treating the manifest field as implemented
wiki reranking (unsupported); keeping an unused no-op stage/client in the new design
(unnecessary scope); deleting existing skill fields (unrelated compatibility change).
