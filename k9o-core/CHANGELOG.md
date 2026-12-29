# Changelog

## 1.6.0

### Upgrading from 1.5

- The platform's address is now `api.k9o.dev`. The old address, `api.k9o.io`, has been switched off, so earlier versions cannot connect on their default address: upgrade, or set the base URL to `https://api.k9o.dev` (your organization's own address is `https://<org>.api.k9o.dev`). Change any `k9o.io` address in your configuration, network allow-lists and content security policies too.
- Upgrade the gateway first or together: the wire JSON is snake_case, this release needs a gateway of the same generation, and the gateway refuses the old camelCase spellings (400 `K9O_RETIRED_WIRE_KEY`).
- Values handed to you as the gateway sent them (record and `meta` maps and error context) carry snake_case names; typed names are unchanged.

### Breaking (names and ids in requests)

- Names and ids are always escaped in request addresses, and a name that is only dots is refused.
- `update()` and `delete()` take one filter, on `id`, and refuse any other filter, `limit`, `cursor` or `count`; a query refuses a second filter on the same column and a filter on a column with a reserved name.

### Breaking (wire names)

- Live stream frames are read with the gateway's snake_case names (`event_type`, `occurred_at`, `event_id`), the names replay answers already use. The old camelCase frames are not read. The SDK's own event names are unchanged, and the platform's keys of an `audit.*` payload (`actor_id`, `actor_kind`, `target_kind`, `target_id` on the wire) are `actorId`, `actorKind`, `targetKind` and `targetId`, live and replayed. Row `values` and your own payloads are untouched.
- A `query` result's `meta.truncated_by` is read as the gateway sends it.
- A storage object's modification time is read from `last_modified`, on an upload answer too.
### Fixed (wire names)

- The approval request is sent as `require_approval`, an upload sends its type as `content_type` and reads `last_modified`, and the raw SQL answer is read as `truncated_by`, `raw_query` and `row_count`, the names the gateway uses. Public names are unchanged.

### Breaking

- The gateway's JSON is now snake_case and it refuses the old camelCase spellings (400 `K9O_RETIRED_WIRE_KEY`), so this release needs a gateway of the same generation. Classes, parameters and properties are unchanged; the client sends and reads the new names. What changes for your code: the maps the client hands on as they are (records, `meta`, `KError.context`, the record `metadata.set` returns) carry the gateway's names, so you read `context["timeout_seconds"]`. Realtime events, replayed ones included, keep the names they had.
- `storage.updateBucket` refuses a name that is not a bucket option (`K9O_INVALID_FIELD_VALUE`) instead of sending it.

### Security (Rampart receipts)

- `rampart.verifyReceipt` refuses an Ed25519 public key of small order, for which one signature can verify for any receipt. The verifier accepted such a key when the key set carried one. The refusal reason is `SIGNATURE`. A wrong key or signature length, a non-canonical key or R, and an S that is not below the group order are refused as before, and the tests now run every Wycheproof Ed25519 vector.
- `rampart.verifyReceipt` refuses a receipt whose signature is not spelled in the standard way, with the reason `MALFORMED`. The last character of a signature has four spare bits, and the SDK ignored them, so one genuine receipt could be written as 16 different strings that all verified. They carried the same verdict: none was a forgery. Receipts from the gateway use the standard spelling. Padding, white space, `+` and `/` were already refused.

### Fixed (Android main thread)

- A call made from Android's main thread, for example in `viewModelScope`, no longer fails with a network error caused by `NetworkOnMainThreadException`. The default transport does all its network work on `Dispatchers.IO`. A transport you pass in chooses its own thread.
- `streams.subscribe` and `realtime.subscribe` end as soon as you stop collecting. Before, a feed with nothing to say held on until its next event, and `first()` on it waited too.

### Fixed (regional address)

- When your organization or its project is in another region, the gateway answers `421 K9O_WRONG_REGION` with the regional address. The client now remembers that address and, for a call that is safe to repeat (`GET`, `HEAD`, `PUT`, `DELETE`), sends it there once. Any other call fails with `K9O_WRONG_REGION`, and the next one goes to the right address. The address is used only if it is your organization's own regional address, over https; a call that carries a step-up proof is never sent again, and a `421` from an extension, a function, an MCP server or a model is left alone. So is a `421` to the request for the Rampart key set. When the answer gives no address, the call fails with `K9O_WRONG_REGION`: nothing is remembered or sent again.
- A `429` or a `5xx` answer to the regional address lookup is no longer remembered: that call uses the address you configured, and the next one asks again. Before, one such answer kept the client on the short address (`https://<org>.api.<domain>`), where calls with credentials are refused, until a new client was created.
- Security: an access token added by an interceptor of the `OkHttpClient` you pass was also sent with the regional address lookup, to the short address you configured. The lookup is now sent without that client's interceptors, cookies and authenticator, so a credential goes only to the regional host.

### Added (change-feed row values and end-user subscriptions)

- `RealtimeEvent.collectionRow()` (`CollectionRow`) reads the row of a `collections.*` event: `collection`, `id` (a String or a number), `values` (column names exactly as stored), `sealed`, `changed` and `valuesOmitted`. It returns null for other events. Sealed values are the opaque stored form, never plaintext; `valuesOmitted` `too_large` means read the row by id; `row_deleted` has no values and there are no old values.
- End users can `realtime.subscribe` to `collections.*` topics with a client whose `tokenProvider` returns their access token. A refusal at connect (401 `token_in_query`, 403 `end_user_topic`) and an `event: error` frame (`K9O_SESSION_EXPIRED`, `K9O_ACCESS_DENIED`, `K9O_METER_UNAVAILABLE`) end the flow with a `KError` and no reconnect.

### Added

- Slow extension calls: a call that takes longer than a request may goes on as a run, and the method waits for its answer. `extensions.get(slug, ExtensionCallOptions(...), ::Binding)` sets `maxWaitMillis`, `runAfterSec`, `onUpdate` and `idempotencyKey`; `extensions.runs` has `get`, `wait` and `cancel`; `ExtensionRun` describes a run. Each call that may write now sends an idempotency key.
- Extension bindings for 22 AI agent extensions, beside `paperless`.
- Extension bindings for the `openai`, `anthropic-claude` and `openrouter` connectors: `models.infer` and `models.usage`.
- Extension bindings for 24 connectors and compliance extensions, called through their routes, `<group>.<verb>`: `bigquery-connector`, `databricks-connector`, `figma`, `gdpr-sar-workflow`, `github`, `gitlab`, `hipaa-audit-exporter`, `hubspot`, `infobip`, `jira`, `linear`, `notion`, `pci-dss-scanner`, `sendgrid`, `shopify`, `slack`, `snowflake-connector`, `soc2-evidence-collector`, `stripe`, `telnyx`, `twilio`, `vonage`, `whatsapp`, `zendesk`.
- Extension bindings for `bitbucket`, `vercel`, `sentry` (`issues.get`, `issues.acknowledge`, `issues.resolve`) and `woocommerce` (records, orders, products, variations, customers, coupons, payment gateways, store settings and sync), called through their routes. WooCommerce has no refund method yet.
- Extension calls: `k9o.extensions.get(slug, ::Binding).<group>.<verb>(...)` calls an installed extension's routes through the client's own address and token, with every redirect refused and no retry. The `paperless` 1.2.5 binding is included, with `submissions.list` and `submissions.delete`. `HttpRequest` gains `bytes` and `followRedirects` (false for these calls; a transport of your own must not follow a redirect then) and `HttpResponse` gains `bytes`.
- The binding generator has a Kotlin emitter (`--lang kotlin`): one `<Class>.kt` per extension, its routes as typed `suspend` methods, plus `GeneratedExtensions.kt` with the slugs and operation tables.
- A `baseUrl` that is plain `http://` on a host that is not loopback is refused at construction with `K9O_INVALID_BASE_URL`. Opt in with `K9O_ALLOW_INSECURE_HTTP=1` (or `true`) or `K9OCore(allowInsecureHttp = true)` (the option wins); one warning per process per host names the host. `OkHttpTransport` follows redirects itself: only 301/302/303/307/308, up to 5 hops, an https to http hop and a `Location` with credentials are refused, and a cross-origin hop keeps only an allow-list of headers and refuses a body re-send (`K9O_REDIRECT_REFUSED`).
- `rampart.jwks()` refuses to fetch the receipt key set over plain `http://` off loopback whatever the opt-in says, and never follows a redirect to http or to another origin. Pass the keys to `verifyReceipt` to avoid the fetch.
- `query` takes `limit` and `timeoutSeconds` (sent in the body only when set). `Envelope` gains `limit`, `truncated` and `truncatedBy` (`"rows"` or `"bytes"`, null when not truncated). A statement that outruns its timeout throws a `KError` coded `K9O_QUERY_TIMEOUT`.

### Changed

- Rampart receipts: verifies `k9o.rampart.classify.v3` with snake_case claims (`input_sha256`, `risk_bp`, `confidence_bp`, `project_id`, `calibration_version`). The camelCase `.v2` typ, the `.v1` typ and a receipt that carries camelCase claim names instead are refused.
- `storage.deleteBucket(name)` no longer takes `empty`, and `DeletedBucket` has `triggersDropped` in place of `objectsDeleted`. The gateway refuses a bucket that still holds objects (409 `bucket_not_empty`) and has no purge option; delete the objects first.
- `realtime.subscribe`: a stream the gateway ends with `event: error` (a filter that timed out, a column that became reveal-gated) now ends the flow with a `KError` carrying that code, after the events before it. It does not reconnect.
- The realtime filter is documented as the `/data` filter without `or`, with `not`.

### Fixed

- A custom `HttpTransport` can no longer follow a redirect around the policy: the client sends through it with `HttpRequest.followRedirects` false and follows or refuses each redirect itself, so a redirect to another origin is refused before anything is sent there on every call, streams included. Before, a custom transport was trusted to apply the policy. It must return a 3xx unfollowed.
- `HttpResponse` and `HttpStreamResponse` take an optional `finalUrl`. When your transport sets it, an answer from another origin than the one asked is refused (`K9O_REDIRECT_REFUSED`).

### Android 6

- On Android 6 (API 23) the library no longer calls a Java method that needs API 24, which made building a client fail.

## 1.5.2

### Changed

- `K9O_TIER_FEATURE_GATED` is no longer documented as an error to expect: the platform no longer gates features by plan.
- README: Architecture at a glance, illustrations, and the package table lists only the packages for that SDK.

## 1.5.0

### Added

- `K9OCore(orgSlug = ...)`: pass your organization's slug instead of `baseUrl` to use `https://<orgSlug>.api.k9o.io`. A full organization address or a custom domain in `baseUrl` is used as given. With neither, construction throws `KError` `K9O_INVALID_BASE_URL` with `context` `{ field: "baseUrl" }`. A malformed `orgSlug` throws `KError` `K9O_INVALID_FIELD_VALUE` with `context` `{ field: "orgSlug", slug }`.
- `metadata.*`: `filter`, `set`, `search`, `vectors.nearest`, `index.get` and `index.declare` for the columns you declare on a collection. Column names in `where`, `search` and `nearest` get the `metadata.` prefix when you leave it out; `set` writes declared columns only. The client checks the surface grammar, limits, cursor rule and the 64-column limit before sending. Gateway codes such as `K9O_METADATA_FIELD_NOT_INDEXED`, `K9O_UNKNOWN_SURFACE` and `K9O_QUERY_RESULT_TOO_LARGE` arrive as `KError`. There is no `subscribe` on `metadata`.
- `realtime.subscribe(topic, filter?, onResync?)`: a reconnecting change feed over server-sent events (`GET /@<slug>/realtime/subscribe`) as a `Flow<RealtimeEvent>`. It reconnects with `Last-Event-ID`, drops events already delivered and calls `onResync` when the gateway cannot resume.
- `realtime.replay(topic, fromSequence?, untilSequence?, limit?, afterAuditEventId?)`: `POST /@<slug>/realtime/replay`, answering `RealtimeReplayPage` (`topic`, `events`, `nextCursor`, `hasMore`, `resync`). `resync` is `"reread-source"` when the topic keeps no ledger; only `audit.project.*` topics keep one. The client checks topic length, sequences, `limit` and `afterAuditEventId` before sending.
- `vectorSearch` on the select builder sends the embedding in the request body.
- `KError.retryAfterSec`: seconds the gateway asks you to wait, when the error carries it.
- `KError.requestId` is now filled from the gateway's `x-k9o-request-id` response header when the error body carries none; a body value still wins. `HttpResponse` and `HttpStreamResponse` take an optional `headers` map so a custom transport can pass response headers.
- `from(c).insertForApproval(record)` and `requireApproval()` on `update(...)` and `delete()`: queue a single-record write for approval (HTTP 202) instead of applying it. `execute()` returns `ApprovalGatedWrite.Queued` with the `QueuedChange` or, when an `auto_approve` policy applies the write at once, `ApprovalGatedWrite.Applied`. Upserts and bulk writes do not take it.
- `ai.generate(..., usageType)`: an optional label recorded with the call.
- `vectors.nearest` and `vectors.upsert`: search an embedding collection with the vector in the request body, and store rows in it.
- `K9OCore(readTimeoutMillis = ...)`: the read timeout of the default transport.
- `rampart.classify`, `rampart.jwks` and `rampart.verifyReceipt`: classify content as clear, suspicious or malicious and check the signed receipt. Receipts are verified with an in-house Ed25519 verifier (no platform provider needed), so it runs on every JVM and on Android API 23 and later. Also `Jcs`, the platform's canonical JSON form. A long input is scored in overlapping windows and the highest injection score decides; past 16 windows (about 6,000 tokens) the answer is 413 `K9O_RAMPART_INPUT_TOO_LONG` with no verdict. 503 `K9O_RAMPART_CLASSIFIER_UNAVAILABLE` still means the classifier could not answer. `RampartVerified.windows` is the number of windows scored (1 when the input fits one window; a present claim that is not a whole number of at least 1 is refused as `malformed`).
- `Moat`: pin your system prompt and check what goes in and what comes out, locally and with no network call. Refuses role and system markers, enforces input and output schemas (a JSON Schema subset) and runs a PII filter you supply.
- `Moat` matches role markers on normalised text: NFKC, combining marks removed, default-ignorable and format characters removed (including combining grapheme joiner, variation selectors and tag characters), a small set of Cyrillic and Greek look-alikes of the marker letters mapped to Latin, case-folded, horizontal whitespace collapsed; checked against the shared marker vectors.

### Fixed

- `KError.recommendation` is now filled when the gateway sends it as an object: the object's `action` text, or its `note`. It was `null` before.

### Changed

- A region-free address (`https://<org>.api.<domain>`) now works with credentials: the client asks it once, without credentials, for the regional address and sends every request there. It also retries once on the regional address a `400 K9O_INVALID_REQUEST_SHAPE` names. Regional, localhost and other addresses are used as given.
- The default read timeout is 60 seconds (was 10). Event streams still have no total read timeout.
- The README example uses the regional address.

## 1.4.0 — 2026-10-26

### Added

- `query(sql, params?)`: run one read-only SQL statement with positional (`List`) or named (`Map`, `:name` placeholders) parameters.
- `search(collection, column, q, ...)`: full-text search over one column, with `language`, `type`, `limit` and `cursor`.
- `from(collection)` data builder: `select`, `insert`, `update` and `delete`, the filters `eq neq gt gte lt lte in notIn like ilike is`, `limit`, `cursor`, `count`, `textSearch` and `vectorSearch`.
- `storage`: buckets (`listBuckets`, `getBucket`, `createBucket`, `updateBucket`, `deleteBucket`) and objects (`upload`, `list`, `remove`, `createSignedUrl`).
- `streams`: `create`, `list`, `get`, `delete`, `publish`, `replay` and `subscribe` (a `Flow` of events that reconnects from the last sequence).
- `ai.generate`: generate text from a prompt (the org's default model unless `model` is given) and read the generated text, finish reason and token usage.

### Changed

- README description.

## 1.3.0 — 2026-10-26

### Changed

- The README now covers the install requirements and shows the expected output of the example.
- Version aligned with the other SDKs. `ai.embed` is still the only call, and the public API is unchanged.


## 1.2.0

First release on Maven Central as `dev.k9o:core-kotlin`.

- `K9OCore` project client with `ai.embed(model?, input)`.
- Errors are thrown as `KError` (`code`, `message`, `context`, `recommendation`, `status`).
- Pure Kotlin on JVM 17, so it also runs on Android. No retries.
