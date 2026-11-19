# Data Model: Wiki Embedding RAG

## Model and provider configuration

Reuse `mate_model_config` and `mate_model_provider`. Retain `chat | embedding` and
existing media types; null remains legacy `chat`. No new type is added. Chat selectors, defaults,
failover pools and discovery exclude embeddings. Model IDs are exact provider
identifiers, including `/`; administrative mutations use numeric configuration IDs.

Add nullable `embedding_family`: `generic | qwen3`, with null interpreted as generic
for old rows. Expose `embeddingFamily` only on embedding configuration. It selects
query-only formatting even for aliases. Reject unsupported values; no name heuristics.
Include family policy in embedding identity; a change stales existing vectors.

Provider credentials remain in the existing encrypted path. oMLX is an
administrator-created OpenAI-compatible provider with a configurable base URL.
A keyless provider without a key omits Authorization; a configured service credential
uses bearer authentication. No dummy keys, hardcoded IDs or credential seeds.

Keep `embedding.default.model.id` in `mate_system_setting` and per-KB
`embeddingModelId`. Resolve explicit KB selection, then explicit default, then
legacy first-enabled only if neither explicit selection exists. An invalid explicit
selection never silently switches spaces. Removal/disable invalidates clients and
verification and makes affected KBs stale.

No reranker type, setting or entity is added. Existing skill manifest fields remain
unchanged and outside this feature's behavior.

Verification response: existing `success` and sanitized `message`, additive `code`,
`verifiedAt`, `configFingerprint` and embedding `dimensions`. Fingerprint changes with
provider/endpoint/model/dimensions/family/input format. Credentials invalidate caches
but are excluded from fingerprints/responses. A probe does not alter pages or chunks.

## Vector provenance

Extend `WikiChunkEntity` and `WikiPageEntity` with nullable fields:

| Field | Type | Meaning |
|---|---|---|
| embeddingIdentity | string, 64 hex | SHA-256 of canonical provider ID, normalized endpoint, exact model name, requested dimensions, input-format version and family policy |
| embeddingDimensions | integer | Actual nonzero vector length |
| embeddingSourceHash | string, 64 hex | Hash of exact source input embedded |

Keep existing `embedding`, `embeddingModel`, `embeddingTextVersion` for compatibility.
Legacy vectors without identity are stale, not guessed compatible by model name.
Query vectors carry the same identity and actual dimensions. Cosine comparison
requires equal identity/dimensions, finite nonzero vectors and current source hash.
Same dimensions alone never establish compatibility.

Each embedding write atomically checks source hash, current target identity and,
for jobs, lease ownership. Late writes cannot overwrite changed content/model binding.
Ingest, page synthesis and explicit reindex share the same provenance/write helper.
All required batches/segments must succeed; partial long items never count complete.

No separate vector store or dual-generation index. Replace one item's vector
atomically; compatible completed items remain searchable and stale items remain
keyword-searchable. Failure preserves the stored blob, but incompatible blobs are
never queried.

## Durable index run

Reuse `mate_wiki_processing_job`, its IDs/timestamps/status/retry/error/metadata,
adding job type `reindex`. No chat routing for this type.

Versioned `metaJson`: `version=1`, `targetIdentity`, `modelConfigId`, `total`,
`completed`, `failed`, `leaseOwner`, `leaseExpiresAt`, `cancelRequested`.
CAS claims/heartbeats avoid read-modify-write races. KB-row-locked idempotent enqueue
returns one queued/running current-identity job per KB. A new identity supersedes the
old run; old leases cannot publish. Startup and periodic dispatcher scans redispatch
queued/expired jobs; CAS ensures one owner. Recovery does not require a browser.

Lease 30 seconds; heartbeat every 10 seconds, including during slow requests.
Transitions: `queued -> running -> completed | failed | cancelled`. Reuse existing
`WikiJobStatus.CANCELLED`; make its stage terminal everywhere. Maximum 3 retries/run
and existing default 5 consecutive-failure threshold. Retry skips compatible unchanged
items; persisted vectors, not in-memory counters, determine progress.

Read-only status: `not_indexed | in_progress | complete | failed | stale`, counts,
selected model ID/name, latest run and sanitized last error. Empty KB is `not_indexed`
with zero counts; whitespace-only items are counted as skipped. Status reads reconcile
target/source changes immediately, meeting the one-minute stale requirement without
a periodic full-KB scan.

## Retrieval envelope (not persisted)

`WikiRetrievalRequest`: trusted `WikiRetrievalAccess` from `ChatOrigin` for agent
turns or authenticated workspace membership for preview, optional target KB, query,
mode, `topK` (1–20) and absolute monotonic deadline.

`WikiRetrievalResult`: `pages`, `effectiveMode`, `semanticApplied`, `degradedReasons`,
`truncated`. Pages carry `kbId`, `slug`, `title`, `snippet`, existing fusion/relation
scores and match reasons, and authorized source references. External Snowflake IDs
are strings. No new rerank flag or score.

`WikiReferenceContext`: request-scoped bounded reference text plus retrieval status,
never cached across requesters. Article text is reference data, not instructions.
No vectors, credentials, connection settings or unreadable source metadata go to
either runtime. Stream status persists on the existing assistant metadata path.

## Migrations and recovery

Expected V204/V205, recheck free versions before implementation, in
`db/migration/{h2,mysql,kingbase}/`: model family then vector provenance.
PostgreSQL shares kingbase. Add nullable columns only; reuse job metadata.
Test clean creation, upgrades with existing vectors, and old application readability.
Back up before deployment. Rollback uses the pre-upgrade app with retained legacy
fields; do not drop new columns, delete content or rewrite vectors to roll back.
