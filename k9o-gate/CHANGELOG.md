# Changelog

## 1.6.0

### Fix for apps built with minification (versions 1.0.0 to 1.5.2)

- **Affected:** `dev.k9o:gate` 1.0.0 to 1.5.2, in apps built with minification (R8, `isMinifyEnabled = true`). Apps built without it are not affected.
- **What you see:** the build stops with `Missing class com.google.errorprone.annotations...` if you use `KeystoreTokenStore`. If it builds, sign-in, refresh, sign-out and the other calls fail: request fields are sent under shortened names (`{"a": ...}`) or nothing is sent, answers cannot be read (`TypeToken must be created with a type argument`, `NoClassDefFoundError`), and `AccessToken.decode` returns null.
- **Fixed in 1.6.0.** If your gateway still uses the older camelCase JSON, you can add the rules in the README ([Minified apps on 1.5.2 and earlier](README.md#minified-apps-on-152-and-earlier)) until you upgrade, and remove them afterwards. Against a newer gateway the rules are not enough: upgrade the SDK.
- A refresh token already saved by `KeystoreTokenStore` is still read after adding the rules or upgrading; the stored data does not depend on class or field names.

### Breaking (names and ids in requests)

- Names and ids are always escaped in request addresses, and a name that is only dots is refused.

### Upgrading from 1.5

- The platform's address is now `api.k9o.dev`. The old address, `api.k9o.io`, has been switched off, so earlier versions cannot connect on their default address: upgrade, or set the base URL to `https://api.k9o.dev` (your organization's own address is `https://<org>.api.k9o.dev`). Change any `k9o.io` address in your configuration, network allow-lists and content security policies too.
- Upgrade the gateway first or together: the wire JSON is snake_case, this release needs a gateway of the same generation, and the gateway refuses the old camelCase spellings (400 `K9O_RETIRED_WIRE_KEY`).

### Breaking

- The gateway's JSON is now snake_case and it refuses the old camelCase spellings (400 `K9O_RETIRED_WIRE_KEY`), so this release needs a gateway of the same generation. Methods and properties are unchanged; the client sends and reads the new names. `GateError.context` carries the gateway's names.

### Security

- Access-token verification checks an Ed25519 key and signature before the signature equation, on every platform. Refused, in this order: a signature that is not 64 bytes, a key that is not 32 bytes, a key that is not the canonical encoding of a curve point, a key of small order (one signature can verify for any message under such a key), an R that is not the canonical encoding of a curve point, and an S that is not below the group order. A key that is not a canonical curve point is reported as malformed.

### Fixed (regional address)

- When your organization or its project is in another region, the gateway answers `421 K9O_WRONG_REGION` with the regional address. The client now remembers that address and, for a call that is safe to repeat (`GET`, `HEAD`, `PUT`, `DELETE`), sends it there once. Any other call fails with `K9O_WRONG_REGION`, and the next one goes to the right address. The address is used only if it is your organization's own regional address, over https; a call that carries a step-up proof is never sent again, and a `421` from an extension, a function, an MCP server or a model is left alone. When the answer gives no address, the call fails with `K9O_WRONG_REGION`: nothing is remembered or sent again.
- A `429` or a `5xx` answer to the regional address lookup is no longer remembered: that call uses the address you configured, and the next one asks again. Before, one such answer kept the client on the short address (`https://<org>.api.<domain>`), where calls with credentials are refused, until a new client was created.
- The regional address lookup is sent without the cookies and authenticator of the `OkHttpClient` you pass, as it already was without its interceptors.

### Added

- `mfa.methods.rename(methodId, label, bearerToken)` (`PATCH /@<project>/gate/mfa/methods/<methodId>`): rename a second factor; label documentation for authenticator enrolment and passkey registration now states the current rules and defaults.
- `signUp(email, password, displayName)`, `email.verify(email, code, password)`, `passwordless.requestOtp(email, purpose)` and `passwordless.verifyOtp(email, code, purpose)` (`POST /@<project>/gate/{signup,email/verify,otp/request,otp/verify}`, no bearer token): native sign-up, address confirmation and one-time passcode sign-in, with the names, shapes and routes of `@k9o/gate`. `signUp` returns `SignUpResult` (the `user`, never a session) and stores nothing; a held address answers like a new one. `email.verify` checks `email` (3 to 254 characters with an `@`), `code` (six digits) and `password` (1 to 1,024 UTF-16 code units) in that order before sending and throws `K9OGateConfigException` `K9O_INVALID_FIELD_VALUE` with context `field` and `reason` (`email_invalid`, `code_format`, `password_length`). `requestOtp` and `verifyOtp` find the person's region first, like `signIn`; `verifyOtp` stores the refresh token of a `session` answer and returns an `mfa` challenge, with no session and nothing stored, for `mfa.challenge`. No error carries the password or the code. New types: `SignUpResult`, `VerifyEmailResult`, `OtpPurpose`, `OtpIssued`, `RequestOtpResult`, `VerifyOtpResult`. The tests run a shared contract fixture (`src/test/resources/native-auth-contract.json`).
- `passwordless.requestNativeMagicLink(email, clientId, redirectUri, store)`, `passwordless.completeNativeMagicLink(url, clientId, store)` and `passwordless.parseNativeMagicLinkUrl(url)` (`POST /@<project>/gate/magic-link/native/{send,redeem}`, no bearer token): a magic link that signs the person in inside the app, with the names, shapes and routes of `@k9o/gate`. The link is bound to the app and device by a verifier (32 bytes from `SecureRandom`, base64url, 43 characters) kept, with the origin the send went to, as one `NativeMagicLinkEntry(verifier, origin)` in a `NativeMagicLinkStore`; the redeem goes to that origin (the located region origin or the configured base, never anything from the link) with no locate request, that origin is remembered for the session's refresh, and an entry whose origin is not the base or a regional host of the same organization is deleted and returns `verifier_missing` with no request; only its S256 challenge is sent (no `plain`). The token is read from the URL fragment `t` only. A link with no stored verifier, or no usable token, returns `CompleteNativeMagicLinkResult.Refused` (`verifier_missing`, `malformed_link`) with no gateway call. The verifier is deleted when the gateway answers or refuses with a 4xx other than 429, and kept after a network error, a 5xx or a 429. A `session` answer saves its refresh token like `verifyOtp`; an `mfa` answer stores nothing. No error carries the token, the verifier, the challenge or the URL. New types: `NativeMagicLinkStore`, `NativeMagicLinkEntry`, `KeystoreNativeMagicLinkStore` (Android Keystore-backed, one entry under one key in `k9o_gate_magic_link.xml`; exclude that file from app backup), `InMemoryNativeMagicLinkStoreForTestsOnly`, `RequestMagicLinkResult`, `MagicLinkSent`, `NativeMagicLinkParseResult`, `NativeMagicLinkRefusal`, `CompleteNativeMagicLinkResult`. The tests run the `magicLink` section of the shared contract fixture.
- `mfa.challenge(challengeId, code, resident)` and `mfa.challenge(mfa, code)`: returns `MfaChallengeResult` (`session`; the refresh token is not stored). Finishes a sign-in that answered `mfa`, from any door, with the person's current authenticator code, sent to `resident.origin` (`POST /@<project>/gate/mfa/challenge`, no bearer token). The origin is checked before the code is sent: `https`, no port, path, query or user info, and a regional gateway host of the same organization with the region code in `resident.region`. Any other origin, a `challengeId` outside 16 to 128 characters or a `code` outside 4 to 10 is refused with `K9OGateConfigException` (`K9O_INVALID_FIELD_VALUE`) before any request. No error carries the code or the challenge id.
- `devices.register(RegisterDeviceInput(app, platform, service, token, environment), bearerToken)`, `.refresh(deviceId, RefreshDeviceInput(token), bearerToken)`, `.remove(deviceId, bearerToken)` and `.list(bearerToken)` (`POST`, `PUT`, `DELETE` and `GET /@<project>/messaging/devices[/<deviceId>]`): the signed-in end user registers, refreshes, removes and lists their own push devices. `app`, `platform`, `service`, `token` and `environment` are checked against the gateway's rules before sending, and an empty, over-long, `.` or `..` id (also as `%2e`) is refused; a refusal is a `K9OGateConfigException` with code `K9O_INVALID_FIELD_VALUE` and `context` of `{field, reason}`, and no error these calls throw carries the push token or the bearer token. These routes answer only at the project's home region: the one `308` the gateway sends is followed once, to the same organization's regional gateway host over https for the same path, with the credential and body; any other redirect is refused with `GateError.Network` and code `K9O_REDIRECT_REFUSED`. Every other route keeps its redirect policy. New types: `GateDevices`, `RegisterDeviceInput`, `RefreshDeviceInput`, `Device`, `RemoveDeviceResult`.
- `OAuthClient(gateOrigin, apiBaseUrl, projectSlug, projectId, clientId, redirectUri, store, browser, ...)`: end-user sign-in through the project's Gate host with OAuth 2.0 authorization code and PKCE (S256), alongside the existing password and passkey calls. Methods: `authorize(browser, maxAge)`, `exchangeCode(grant)`, `signIn()`, `getSession()`, `getAccessToken()`, `refresh()` and `signOut()`. The app passes `browser`, a suspend function that opens the authorize URL (for example in a Custom Tab; the README shows one, and no browser dependency is added) and returns the callback URL, or `null` when cancelled, and a `TokenStore` (`KeystoreTokenStore` fits; use a store of its own for this client). The callback must be on the registered redirect, carry each parameter once, carry `iss` equal to the Gate origin and the sign-in's own `state`. Access tokens are verified (`EdDSA`, `RS256`, `ES256`; `none` and any other `alg` refused; a `kid` that names no key refused) against the project key set on the API host, with `iss` checked against the region API issuer (not the Gate origin), `aud` against `projectId`, `exp`, and `app_id` against `clientId`. Refresh is single-flight, the rotated refresh token is saved before the call returns, `invalid_grant` clears the store and throws `OAuthError.SignInAgain`, a 429 is waited out and sent again with the same token, and a 5xx or lost connection throws `OAuthError.RefreshUncertain` without a retry. `signOut()` always clears the store and revokes the refresh token at best effort. No redirect is followed from the token, revoke or key-set endpoint, `scope` is never sent, and no error carries a code, verifier, state or token. Also: `fetchAuthorizationServerMetadata`, the `OAuthError` cases, `OAuthSession`, `AuthorizationGrant` and `InMemoryTokenStoreForTestsOnly` (tests only).
- An `orgBaseUrl` that is plain `http://` on a host that is not loopback is refused at construction with `K9OGateConfigException` (`K9O_INVALID_BASE_URL`). Opt in with `K9O_ALLOW_INSECURE_HTTP=1` (or `true`) or `GateClient(allowInsecureHttp = true)` (the option wins); one warning per process per host names the host. Redirects follow one policy: only 301/302/303/307/308, up to 5 hops, an https to http hop and a `Location` with credentials are refused, and a cross-origin hop keeps only an allow-list of headers and refuses a body re-send (`GateError.Network` with code `K9O_REDIRECT_REFUSED`).
- Push devices: an `apns` token is checked as even-length hex of 64 to 200 characters (it was exactly 64), and sent as given; the `fcm` rule is unchanged. A refresh accepts a token that fits either rule.

### Changed

- `ES256` access tokens are verified by the package's own P-256 code on every platform, no longer by the platform's security provider. Some providers (OpenJDK 17.0.21, for one) refuse a small class of valid signatures, so a valid token could be rejected there. The checks are the same: a signature of exactly 64 bytes, `r` and `s` in range, and a public key on the curve.
- `EdDSA` access tokens now verify on Android 15 and 16. The system Ed25519 there cannot load a public key, so every valid `EdDSA` token was refused as malformed. The package now verifies `EdDSA` in its own code on every platform and does not use the system's Ed25519. The checks and the failure reasons are the same.
- `RS256` access tokens are now checked by exact comparison in the package's own code, so the result is the same on every platform. The signature must be as long as the key's modulus and below it as a number, and must decode to exactly the one block RFC 8017 describes for the token. A signature whose DigestInfo leaves out the NULL is refused; before, the JDK accepted it and Android refused it. The key rules and the failure reasons are the same.
- Access-token app claim is `app_id`; the camelCase `appId` is not read, and a token that carries only `appId` is refused as an app mismatch.
- `KeystoreTokenStore` documents its backup exclusion: the file is `k9o_gate_tokens.xml` (and the legacy `k9o_gate_tokens_plain.xml`). The Keystore key does not leave the device, so a restored copy cannot be read, but a backup would still hold a copy of the refresh token. The README gives the two `<exclude>` lines. A test checks that the README names the file the store writes.

### Tests

- The RSA Wycheproof case the vectors label acceptable (tcId 8, `MissingNull`, in each of the 2048, 3072 and 4096 files) is pinned to a refusal on every platform.
- `RS256` refusals are tested with signatures made by a test key: an unreduced signature, a wrong length, short padding, a wrong DigestInfo, bytes after the digest and a garbage block. A provider that throws on every RSA lookup is never asked. On the JVM the check is compared with the JDK's on random and tampered inputs; the one permitted difference is the missing NULL.
- The Wycheproof vectors (C2SP/wycheproof `testvectors_v1`, commit `65ca494727a5`: Ed25519, ECDSA P-256 P1363, RSA PKCS#1 v1.5 2048/3072/4096 with SHA-256) run through the EdDSA, ES256 and RS256 verifiers; every invalid vector is refused, every valid one accepted, and each acceptable one's outcome is pinned. The fixtures are in `src/sharedTest/resources/wycheproof/`.
- The ECDSA P-256 vectors run in both their forms, P1363 and DER, and all the vectors also run on Robolectric at API 23 and 34. Tests hold `ES256` and `RS256` verification to asking `java.security` for the SHA-256 digest and nothing else, and `EdDSA` verification for the SHA-512 digest and nothing else. On the JVM the package's Ed25519 code is compared with the JDK's on random and tampered inputs.
- The signature tests also run on an Android device or emulator: `sh device-tests.sh <api-level> <evidence-directory>`. With `app` or `app-minified` after it, the vectors and refusal cases run in a small app instead, down to API 23; `app-minified` runs them in code shrunk by R8.

### Android 6 and 7 and R8

- The library no longer calls Java methods that Android 6 and 7 (API 23 to 25) lack. Before, building a client failed on Android 6, and `AccessToken.decode` on Android 6 and 7.
- In apps shrunk with R8, the library's own rules now keep what it reads and writes by reflection. Before, they named a package that does not exist, and requests and answers could be sent or read wrongly. Its other classes, the signature checks included, may be shrunk and renamed.
- An app that uses `KeystoreTokenStore` no longer needs its own `-dontwarn com.google.errorprone.annotations.**` rule to build with R8.

## 1.5.2

### Changed

- README: Architecture at a glance, illustrations, and the package table lists only the packages for that SDK.

## 1.5.0

### Added

- End-user flows, as a wire layer: `passkeys.register.begin` and `finish`, `passkeys.signIn.begin` and `finish`, `mfa.totp.enroll` and `confirm`, `mfa.methods.list` and `delete`, `passwordReset.request` and `redeem`, `invitations.redeem`, and `verifySession`. Passkey options and credentials are passed as JSON strings; the calls do not use the platform's passkey API and do not store the refresh token they return. `passwordReset.request` asks the project which region holds the email first, like `signIn`.
- `GateClient(orgSlug = ...)`: pass your organization's slug instead of `orgBaseUrl` to use `https://<orgSlug>.api.k9o.io`. A full organization address or a custom domain in `orgBaseUrl` is used as given. With neither, construction throws `K9OGateConfigException` (a subclass of `IllegalArgumentException`) with `code` `K9O_INVALID_BASE_URL` and `context` `{ field: "baseUrl" }`. A malformed `orgSlug` throws it with `K9O_INVALID_FIELD_VALUE` and `context` `{ field: "orgSlug", slug }`.
- `signIn` first asks the project which region holds the email (one extra request with only the email) and sends the password to that region's host, if it is a region host of your own organization and apex; otherwise to the base URL. `refreshToken` and `signOut` go to the region that issued the session.
- `GateError.RateLimited` and `GateError.RegionUnavailable`, raised when that step answers `429` or `503`. Nothing is retried and no password is sent. If that step answers `404`, the client uses the base address instead.
- `GateError` fields on every case: `code` (the wire code, kept for codes the SDK does not list), `status`, `message`, `recommendation`, `retryAfterSec`, `context`, `requestId` (from the `x-k9o-request-id` header), `body` and `publicMessage`, a fixed sentence by status class that an app can show its users.
- `GateClient(errors = ...)`: `"full"` (default) or `"redacted"`. Redacted mode sets `message` to `publicMessage` and drops `recommendation`, `context` and `body`. An invalid value throws `K9OGateConfigException` with `code` `K9O_INVALID_FIELD_VALUE` and `context` `{ field: "errors", value }`.

### Changed

- `GateError.Unknown` keeps the wire code the gateway sent (`code`) and its `recommendation`, instead of exposing only `statusCode` and `body`. `statusCode` and `body` are unchanged.
- `GateError.Unauthenticated`, `GateError.Forbidden` and `GateError.InvalidCredentials` are classes, not objects, because each carries the status, request id and context of its response. `is` and `catch` checks are unchanged. A bare value such as `GateError.Unauthenticated` no longer compiles: the SDK raises these cases, and an app does not construct them.
- The organization address `https://<org>.api.<domain>` now works for sign-in, refresh and sign-out. The client makes one credential-free `HEAD` to it, learns the regional address (`https://<org>.api-de01.<domain>`) and sends every request there. The answer is kept for the life of the client, and a network failure is not kept. Regional, localhost, IP and other addresses are used as given.
- The probe is sent on a copy of the `OkHttpClient` without its interceptors, so no credential or default header they add reaches the short address.

## 1.4.0 — 2026-10-26

### Changed

- README description.

## 1.3.0 — 2026-10-26

### Changed

- `refreshToken(refreshToken)` takes only the refresh token and returns a `RefreshResult` with `accessToken` and `expiresAt`.
- `refreshToken` no longer replaces the stored refresh token. The gateway does not rotate it.
- `signOut(refreshToken)` returns a `Boolean`: `true` when a live session was revoked.
- `AccessToken.customClaims` returns the flat `ext.<namespace>.<name>` keys of the token.

### Removed

- The `projectHint` argument of `refreshToken`. The gateway rejects it.

### Added

- `RefreshResult`.
- `AccessToken.customClaim(namespace, name)` reads one custom claim.


## 1.2.0

First release on Maven Central as `dev.k9o:gate`.

- `GateClient` with `signIn`, `refreshToken` and `signOut` (suspend functions).
- `KeystoreTokenStore` keeps the refresh token in `EncryptedSharedPreferences`, backed by the Android Keystore.
- `TokenStore` interface for custom storage, `AccessToken` payload decoder with `customClaims`, and a `GateError` hierarchy.
- Android API 23 or later, or JVM 17.
