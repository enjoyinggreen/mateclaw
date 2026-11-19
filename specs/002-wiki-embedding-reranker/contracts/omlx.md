# oMLX Embedding Provider Contract

## Evidence and scope

Public wire behavior was researched against oMLX **v0.7.3rc1**, commit
`e75905bc95f78f1f2d98ed2bb7a4396d371326b3`.
This revision makes no local requests. The user's successful DWQ connectivity
screenshot reports 4096 dimensions; it is not end-to-end or latency acceptance.
External wiki reranking is deferred; no rerank route/client/fixtures are required.

- [Server routes and authentication](https://github.com/jundot/omlx/blob/e75905bc95f78f1f2d98ed2bb7a4396d371326b3/omlx/server.py)
- [Embedding schemas](https://github.com/jundot/omlx/blob/e75905bc95f78f1f2d98ed2bb7a4396d371326b3/omlx/api/embedding_models.py)
- [Embedding implementation](https://github.com/jundot/omlx/blob/e75905bc95f78f1f2d98ed2bb7a4396d371326b3/omlx/models/embedding.py)
- [Model discovery and IDs](https://github.com/jundot/omlx/blob/e75905bc95f78f1f2d98ed2bb7a4396d371326b3/omlx/model_discovery.py)

## Service identity and authentication

Provider Base URL example: `http://127.0.0.1:8000/v1`, reachable from the backend.
Normalize terminal `/v1` exactly once; never append it twice. `/v` and
`/admin/dashboard?...` are not valid API bases. GET `/v1/models` returns
`{object:"list",data:[{id,owned_by,max_model_len,...}]}`; preserve exact `data[].id`
or use an operator-confirmed ID. Dashboard HF labels need not equal inference IDs.
Discovery proves neither readiness nor residency; unknown IDs do not trigger downloads.

Omit Authorization only for a provider configured keyless with no key.
When authentication is enabled, use the oMLX service key via its bearer scheme
through existing encrypted provider settings. Never introduce placeholder keys,
copy GitHub tokens, print credentials or infer keyless mode merely from loopback.
Earlier unauthenticated discovery returned 401, so the user's service requires
authentication; genuinely keyless services remain supported.

## Embeddings

POST `/v1/embeddings`, application/json:

```json
{
  "model": "<exact embedding inference id>",
  "input": ["first passage", "second passage"],
  "encoding_format": "float"
}
```

Optional positive `dimensions` truncates output. Text-only integration uses `input`,
not multimodal `items`. Example response for the two inputs:

```json
{
  "object": "list",
  "data": [
    {"object": "embedding", "index": 0, "embedding": [0.1, 0.2]},
    {"object": "embedding", "index": 1, "embedding": [0.3, 0.4]}
  ],
  "model": "<exact embedding inference id>"
}
```

Require exactly one output per input, unique in-range indices, equal nonzero
dimensions and finite nonzero vectors; reorder by index. Reject malformed bodies
and error bodies even after HTTP 200. No readiness on empty/invalid output.

oMLX has no embedding `instruction` request field. For explicit `embeddingFamily=qwen3`,
prepend retrieval queries exactly once with:
`Instruct: Given a web search query, retrieve relevant passages that answer the query\nQuery: {query}`.
Documents use existing wiki format without the query prefix. Generic/legacy
providers keep existing behavior. Include family/format policy in vector identity;
aliases require explicit family selection, not name heuristics.

Reuse `EmbeddingModelFactory` and its SDK adapter where possible; add only the
query/document formatting wrapper needed. Disable query retry amplification and
apply deadlines through full-body consumption, not just response headers.

## Cold loading and cancellation

Loading may produce no bytes. Embeddings may emit leading whitespace keepalives,
then JSON or an error after HTTP 200. Tolerate whitespace but retain the monotonic
deadline and full schema validation.

Fixed admission: one active inference per provider, no unbounded queue,
30-second cooldown after timeout; fall back promptly on saturation. Query semantic
work <=1800 ms and total retrieval <=3000 ms, including local work. Explicit
Verify/index may take <=120 seconds. Client cancellation bounds MateClaw resources,
not proof that remote GPU work stopped. No automatic download/load/unload management.

Contract tests use a local fake service for keyless/authenticated headers, exact
IDs, URL normalization, Qwen3 formatting, index mapping, invalid vectors, silent
loading, keepalives, 200 error bodies and cancelled/late responses. Real quality,
residency, capacity and latency remain separately authorized acceptance evidence.
