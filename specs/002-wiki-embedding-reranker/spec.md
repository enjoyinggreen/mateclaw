# Feature Specification: oMLX Embeddings for Working Wiki RAG

**Feature ID**: `002-wiki-embedding-reranker` (stable directory name; actual branch `feature/copilot_runtime`, current checkout approved by the user)

**Created**: 2026-10-29

**Status**: Embedding-only scope confirmed 2026-10-30; revised design requires phase approval before implementation

**Input**: User description: "setup embedding and reranker model and make RAG wiki work"

## Current Scope — 2026-10-30

The user deferred wiki candidate scoring/reordering through an oMLX Reranker.
US2, FR-003 and SC-003 are deferred, retaining their IDs for history only.
No reranker model settings, client, calls, new skill rerank behavior or reranking
quality/overhead benchmark is authorized.

Retain oMLX embeddings, keyword/vector hybrid retrieval with its existing fusion
and relation ranking, safe indexing, and authorized native/Copilot excerpts and
citations. Baseline loaded-search p95 <2 seconds and the end-to-end 3-second
retrieval deadline remain. Existing skill manifest fields and saved model
configuration are unchanged. The feature directory keeps its original name for
stable references; it does not imply reranking is in scope. Revised plan/tasks
must pass consistency analysis and phase approval before implementation resumes.

## Clarifications

### Session 2026-10-30

- Q: Should this release score/reorder wiki candidates through an oMLX Reranker? → A: No; defer that functionality and retain embedding-backed wiki RAG without an external reranker.
- Q: Which embedding service must this release support? → A: Use locally hosted oMLX; the earlier choice to also support reranking was superseded by its deferral.
- Q: Which employees must be able to answer questions using the wiki in this release? → A: Both native-runtime and GitHub Copilot employees.
- Q: How should wiki search behave while oMLX is loading a model that is not yet in memory? → A: Return completed authorized keyword results or an empty unavailable response within the deadline, visibly mark reduced quality, and apply normal latency targets to loaded models.
- Q: What latency targets apply with loaded models? → A: Search p95 is under 2 seconds; all retrieval is bounded by 3 seconds. The former reranking overhead target is deferred.
- Q: How does project-memory precedence affect automatic wiki retrieval? → A: Ordinary project recall keeps memory precedence, but explicit wiki questions always attempt authorized retrieval, including questions that also request project recall.
- Q: What work does the 3-second deadline cover? → A: All retrieval work, including database queries, filtering, model calls and excerpt construction.

## User Scenarios & Testing *(mandatory)*

### User Story 1 - Configure an embedding model and get semantic wiki search (Priority: P1)

An administrator picks an embedding model, supplies its credentials, and checks that it works. After that, wiki knowledge bases index their content as vectors, and a search for a concept finds relevant pages even when the query shares no keywords with them.

**Why this priority**: Without a working embedding model, the wiki falls back to keyword-only search, so "RAG wiki" does not work. This story alone makes semantic retrieval usable.

**Independent Test**: Configure one embedding model, build or rebuild a knowledge base containing a few documents, and search with a paraphrased question that shares no keywords with the target page. The page is returned.

**Acceptance Scenarios**:

1. **Given** no embedding model is configured, **When** an administrator opens the wiki or model settings, **Then** the page shows that semantic search is unavailable and why, along with the steps to fix it.
2. **Given** an administrator enters embedding model details, **When** they run a verification, **Then** the system reports success or a specific, actionable failure (bad credentials, unknown model, unreachable endpoint) without changing existing indexed data.
3. **Given** a verified embedding model and a knowledge base with documents, **When** indexing completes, **Then** every nonempty extractable page and chunk is searchable semantically, empty items are explicitly counted as skipped, and the knowledge base shows its indexing status and model used.
4. **Given** a paraphrased question, **When** a user searches the wiki, **Then** the relevant pages are returned ranked above unrelated ones.

---

### User Story 2 - Reranker configuration (Deferred)

Removed from this release at the user's request. No implementation or acceptance
work is assigned; existing keyword/vector fusion and relation ranking remain.

---

### User Story 3 - Agents answer from the wiki with citations (Priority: P1)

A user asks a native-runtime or GitHub Copilot employee (agent) bound to a knowledge base a question. The agent retrieves relevant wiki content using keyword/vector hybrid search and answers using that content, citing the source pages.

**Why this priority**: This is the end-to-end "RAG works" outcome users care about.

**Independent Test**: Ask a question whose answer exists only in an uploaded wiki document. The reply contains the correct information and links to the source page. Ask a question not covered by the wiki, and the agent says it has no supporting content instead of inventing an answer.

**Acceptance Scenarios**:

1. **Given** a knowledge base with indexed documents, **When** a user asks a question covered by them, **Then** the answer reflects that content and cites the source page(s).
2. **Given** a question not covered by the knowledge base, **When** the user asks it, **Then** the agent does not present unsupported claims as sourced from the wiki.
3. **Given** embedding failures, **When** the user asks a question, **Then** retrieval falls back to authorized keyword results (or an unavailable response if no safe results finish) and the user is told retrieval quality is reduced.
4. **Given** the same knowledge base and knowledge-covered question, **When** tested separately with a native-runtime employee and a GitHub Copilot employee, **Then** both retrieve authorized source content and provide correct page citations.
5. **Given** a substantive question with relevant authorized wiki content, other than ordinary project recall without an explicit wiki request, **When** a Copilot turn starts and retrieval completes within its deadline and context budget, **Then** it receives bounded relevant excerpts and source identifiers automatically, and can use permitted wiki search/read tools for additional detail.
6. **Given** a user or employee cannot read a knowledge base or page, **When** automatic retrieval or a wiki tool runs, **Then** neither its content nor its title, snippet or source identifiers are sent to the runtime.
7. **Given** a question requesting project recall, **When** it also explicitly asks for wiki information, **Then** both runtimes attempt authorized wiki retrieval; ordinary project recall without an explicit wiki request retains memory precedence.

---

### User Story 4 - Switch or repair the embedding model safely (Priority: P3)

An administrator changes the embedding model or recovers from a failed indexing run. The system detects that existing vectors no longer match the active model, shows which knowledge bases are stale, and lets the admin re-index them without data loss.

**Why this priority**: This is a maintenance and safety concern. It matters once the basic flow works.

**Independent Test**: Change the model after indexing a knowledge base. The knowledge base is flagged as needing re-index, incompatible old vectors are excluded, keyword fallback remains available, and a re-index brings it back to current.

**Acceptance Scenarios**:

1. **Given** vectors built with model A, **When** the active model changes to B, **Then** mixed-model vectors are never compared against each other and the stale knowledge base is flagged.
2. **Given** indexing fails partway, **When** the admin retries, **Then** only unfinished or changed items are processed, compatible completed vectors remain searchable, and all authorized content retains keyword availability.

---

### Edge Cases

- The embedding provider rejects requests because of rate limits or oversized input: indexing retries or pauses and reports progress, without silently skipping content.
- Repeated failures during indexing stop the run after a threshold and surface the cause, instead of looping.
- A knowledge base is empty, or a document yields no extractable text.
- The model's output dimension differs from existing stored vectors.
- Credentials are missing, expired or revoked after initial setup.
- Very long documents exceeding the model's input limit.
- A question and documents in different languages (for example Chinese and English).
- Secrets (API keys) must never appear in the UI, logs or API responses after they are saved.
- An oMLX model is not loaded or has been evicted from memory: searches fall back at the request deadline and display reduced-quality status rather than waiting indefinitely; indexing reports a retryable loading failure without marking the affected content complete.
- A continuation or acknowledgement such as "continue" or "好的" carries no new topic: skip automatic retrieval rather than inject unrelated pages; permitted wiki tools remain available.
- Retrieved pages contain instruction-like text: treat excerpts as reference data, not authority to change the employee's instructions or permissions.
- Relevant excerpts exceed the remaining context budget: omit or truncate excerpts while preserving source identifiers for retained material; never drop the current question to make room.
- Database queries, permission filtering or excerpt construction are slow: return completed authorized results or a reduced-quality unavailable response within the shared 3-second deadline. An interrupted lookup is not evidence that no matching page exists.

## Requirements *(mandatory)*

### Functional Requirements

- **FR-001**: Administrators MUST be able to register, select and verify one embedding model for wiki semantic search from the product's existing settings, without editing files or restarting the server.
- **FR-002**: Verification MUST report a clear pass or a specific failure reason, and MUST NOT modify existing indexed data.
- **FR-003**: **Deferred** — separate reranker registration/selection/verification is outside this release.
- **FR-004**: Each knowledge base MUST use the system default embedding model unless a per-knowledge-base model is chosen. The model actually in use MUST be visible to administrators.
- **FR-005**: The system MUST index wiki content (pages and chunks) with the active embedding model and show per-knowledge-base indexing status (not indexed, in progress, complete, failed, stale).
- **FR-006**: Hybrid search MUST combine keyword and compatible semantic results using the existing fusion and relation ranking, without an external reranker.
- **FR-007**: If the embedding model is unavailable, search MUST fall back to completed authorized keyword results within FR-016's deadline. If no safe results complete, return an empty unavailable response. The degraded state MUST be visible to the user or administrator.
- **FR-008**: Vectors created by different models MUST NOT be compared against each other. Changing the model MUST mark affected knowledge bases as stale and offer re-indexing.
- **FR-009**: Re-indexing MUST be resumable, retain authorized keyword availability and preserve compatible completed vectors until replaced. Incompatible previous vectors MUST remain excluded from semantic comparison.
- **FR-010**: Native-runtime and GitHub Copilot agents bound to a knowledge base MUST retrieve using the same keyword/vector hybrid pipeline, enforce existing workspace and knowledge-base access permissions, and cite the wiki pages they used. Extending other runtimes is outside this release's scope.
- **FR-011**: API keys and other credentials MUST be stored encrypted, MUST be write-only in the UI and API, and MUST NOT be logged.
- **FR-012**: Settings and status text MUST be available in both supported UI languages (English and Chinese) with no mixed-language labels.
- **FR-013**: Indexing and retrieval failures MUST be recorded with enough detail (stage, cause, affected knowledge base) for an administrator to diagnose them.
- **FR-014**: Installations without an embedding model MUST retain keyword search, existing tool arguments and legacy preview response shapes. Additive status, shared access enforcement and the bounded deadline still apply.
- **FR-015**: Administrators MUST be able to configure their local oMLX service for embeddings. Setup and verification MUST work without requiring a hosted provider.
- **FR-016**: All retrieval work MUST complete or return a degraded response within one 3-second deadline, including database queries, authorization filtering, model loading/inference and excerpt construction across all knowledge bases. Return completed authorized keyword results when available; if no safe results finish in time, return an empty result set marked unavailable/reduced-quality, not a confirmed no-match. Loading MUST NOT be reported as successful verification before a model request succeeds.
- **FR-017**: For substantive questions other than ordinary project recall without an explicit wiki request, Copilot MUST automatically receive relevant wiki excerpts when authorized matches are retrieved within the shared deadline and available context budget. Explicit wiki questions MUST attempt authorized retrieval even when they also request project recall; ordinary project recall retains structured-memory precedence. Copilot MUST also retain permitted wiki discovery, search and read tools for follow-up retrieval. Empty or acknowledgement-only messages MUST NOT trigger unrelated automatic excerpts.
- **FR-018**: Automatically supplied excerpts and wiki tool results MUST include source identifiers sufficient to read and cite the originating page. Wiki content MUST be identified as reference data rather than instructions. Retrieval MUST NOT send vectors, provider credentials or the entire knowledge base to Copilot.
- **FR-019**: Automatic retrieval and wiki tools MUST enforce the current requester's workspace access, employee knowledge-base visibility, page-read permissions and applicable tool policy before exposing content or source metadata. Automatic retrieval MUST NOT bypass a policy denial of wiki access.

### Key Entities

- **Embedding model configuration**: The administrator-selected model used to turn text into vectors, with its provider, credentials, verification status and the model identity recorded on every vector.
- **Knowledge base index state**: Per knowledge base, the model used, indexing status, counts of indexed and failed items, and a stale flag.
- **Retrieval result**: A passage or page with its source, hybrid relevance order, semantic-retrieval indicator and degradation status.
- **Answer citation**: The link between an agent's answer and the wiki page(s) it drew from.

## Success Criteria *(mandatory)*

### Measurable Outcomes

- **SC-001**: An administrator can configure and verify an embedding model in under 5 minutes using only the product's UI.
- **SC-002**: After indexing, at least 90% of a fixed set of paraphrased sample questions return the target page within the top 5 results.
- **SC-003**: **Deferred** — reranking top-1 improvement is not a release gate.
- **SC-004**: With the embedding model loaded, hybrid searches have p95 under 2 seconds on a knowledge base of up to 1,000 pages. All retrieval modes MUST return results or a degraded response within 3 seconds, including database queries, filtering, model calls and excerpt construction. Cold loading returns completed fallback results or an empty unavailable response with a reduced-quality notice within that same deadline.
- **SC-005**: When the embedding service is unreachable, 100% of searches return completed authorized fallback results or a controlled empty response and show the degraded state. Distinguish a completed no-match from unavailable retrieval. Zero searches fail with an unhandled error.
- **SC-006**: After a model change, 0% of searches mix vectors from different models, and every affected knowledge base is flagged as stale within one minute.
- **SC-007**: In a manual review of the same 20 knowledge-covered questions for each of the native and GitHub Copilot runtimes, at least 90% of answers in each runtime include a correct citation to a source page.
- **SC-008**: No credential appears in any UI view, API response or log line produced during setup, verification, indexing or search.

## Assumptions

- The wiki already has hybrid (keyword + vector) retrieval, a per-knowledge-base embedding model binding, and chunk-level vectors; this feature makes them configurable, observable and reliable.
- The target service is the administrator's locally hosted oMLX instance, shown at `http://127.0.0.1:8000`. Its address must be configurable and reachable from the MateClaw server. Credentials are supplied only if the service requires them. Live calls need separate authorization, and automated tests use test doubles.
- Embedding model configuration mutations are managed alongside existing model settings and are available only to global administrators.
- A single system-wide default embedding model is enough for the first release, with optional per-knowledge-base override as already supported.
- External wiki reranking and changes to the skill manifest's `knowledge.rerank` field are outside this release.
- Re-indexing runs as a background job and may take time proportional to knowledge base size.
- The user supplied a screenshot of successful verification of `mlx-community/Qwen3-Embedding-8B-4bit-DWQ` with 4096 dimensions after correcting the service URL. This proves that UI connectivity probe only, not indexing, default selection, Qwen3 query formatting, retrieval quality or latency. The mxfp8 embedding variant remains an unverified candidate; no new live verification is performed by this plan.
- Existing embedding providers remain supported; adding other new services or local in-process model execution is outside this feature's scope.
- Out of scope: new chunking strategies, new document import formats, multi-tenant billing for model usage, and fine-tuning models.

## Brainstorm Log

### 2026-10-30

- The user requested inspection of how wiki knowledge reaches Copilot rather than supplying a sample question.
- Code inspection found that Copilot receives its saved employee prompt, memory-enriched input and conversation history, and can expose bound wiki tools through the existing guarded bridge. It does not currently call the native path's wiki overview or per-question relevant-context builder.
- The user chose automatic relevant excerpts plus permitted wiki tools, rather than tools-only retrieval.
- Embedding stays in MateClaw/oMLX; Copilot receives bounded authorized text and citation identifiers, not vectors or model-service credentials.
- Added acceptance cases for automatic context and denied-content exclusion, plus edge cases for acknowledgements, instruction-like source text and context limits.
- The user approved the refined scope for planning. Protocol contracts, concrete context budgets and model selections remain planning decisions, not verified integration behavior.
- The user subsequently deferred oMLX wiki reranking and requested embedding-only replanning, task synchronization and analysis. US2/FR-003/SC-003 remain reserved as deferred IDs; existing skill manifest fields are not wired into this release.
