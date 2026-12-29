# dev.k9o:gate

Official Kotlin SDK for [Kilimanjaro](#81-about-kilimanjaro) Gate.
Sign users in from your Android and Kotlin app with Gate: sign in, refresh the session and sign out,
with the refresh token kept in the platform's secure storage.
A Gate token also scopes each data request to the signed-in user.

Requires Android API 23 or later (or JVM 17) and Kotlin 1.9 or later.

## Contents

**A. Get started**

1. [Install](#1-install)
2. [Choose the right package](#2-choose-the-right-package)
3. [Quick start](#3-quick-start)

**B. Sessions**

4. [Sign in through the Gate host (OAuth)](#4-sign-in-through-the-gate-host-oauth)
5. [Token storage](#5-token-storage)

**C. Use the token**

6. [Custom claims](#6-custom-claims)

**D. Troubleshoot**

7. [Errors](#7-errors)

**E. Reference**

8. [Appendix](#8-appendix)
   - 8.1 [About Kilimanjaro](#81-about-kilimanjaro)

## A. Get started

### 1. Install

```kotlin
// build.gradle.kts
dependencies {
    implementation("dev.k9o:gate:1.6.0")
}
```

#### Minified apps on 1.5.2 and earlier

In versions 1.0.0 to 1.5.2 the library's own R8 rules name a package that does not exist. In an app built with minification (`isMinifyEnabled = true`), sign-in and the other calls fail. Upgrading to 1.6.0 fixes this.

The rules below help only while your app talks to a gateway from before the change to snake_case JSON. Against a newer gateway, 1.5.2 and earlier cannot sign in with or without them, because the field names differ: upgrade to 1.6.0 together with the gateway (see the [changelog](CHANGELOG.md)). If your gateway is still the older one, add these rules to your app's `proguard-rules.pro`, and remove them after you upgrade:

```proguard
# k9o Android SDK 1.5.2 and earlier, apps built with minification. Remove after upgrading to 1.6.0.

# R8 otherwise stops with "Missing class com.google.errorprone.annotations..." (from the token store's crypto library).
-dontwarn com.google.errorprone.annotations.**
# Only if the app also uses dev.k9o:barbican.
-dontwarn java.awt.**

# Needed by dev.k9o:gate and dev.k9o:kibo-vault.
-keepattributes Signature,RuntimeVisibleAnnotations,AnnotationDefault
-keep,allowobfuscation,allowshrinking class com.google.gson.reflect.TypeToken
-keep,allowobfuscation,allowshrinking class * extends com.google.gson.reflect.TypeToken

# dev.k9o:gate. A rule for a class your version does not have does nothing.
-keep class dev.k9o.gate.Envelope { <fields>; }
-keep class dev.k9o.gate.WireKError { <fields>; }
-keep class dev.k9o.gate.EndUser { <fields>; }
-keep class dev.k9o.gate.Session { <fields>; }
-keep class dev.k9o.gate.AuthResult { <fields>; }
-keep class dev.k9o.gate.RefreshResult { <fields>; }
-keep class dev.k9o.gate.LocateBody { <fields>; }
-keep class dev.k9o.gate.LocateAnswer { <fields>; }
-keep class dev.k9o.gate.SignInBody { <fields>; }
-keep class dev.k9o.gate.RefreshTokenBody { <fields>; }
-keep class dev.k9o.gate.SignOutBody { <fields>; }
-keep class dev.k9o.gate.SignOutResponse { <fields>; }
-keep class dev.k9o.gate.RevokeAllResponse { <fields>; }
-keep class dev.k9o.gate.VerifySessionBody { <fields>; }
-keep class dev.k9o.gate.VerifySessionResult { <fields>; }
-keep class dev.k9o.gate.VerifiedClaims { <fields>; }
-keep class dev.k9o.gate.EmptyBody { <fields>; }
-keep class dev.k9o.gate.BeginPasskeySignInBody { <fields>; }
-keep class dev.k9o.gate.Passkey { <fields>; }
-keep class dev.k9o.gate.FinishPasskeyRegistrationResult { <fields>; }
-keep class dev.k9o.gate.FinishPasskeySignInResult { <fields>; }
-keep class dev.k9o.gate.TotpEnrollBody { <fields>; }
-keep class dev.k9o.gate.TotpEnrollment { <fields>; }
-keep class dev.k9o.gate.EnrollTotpResult { <fields>; }
-keep class dev.k9o.gate.TotpConfirmBody { <fields>; }
-keep class dev.k9o.gate.TotpFactor { <fields>; }
-keep class dev.k9o.gate.ConfirmTotpResult { <fields>; }
-keep class dev.k9o.gate.MfaMethod { <fields>; }
-keep class dev.k9o.gate.ListMfaMethodsResult { <fields>; }
-keep class dev.k9o.gate.MfaMethodDeleteBody { <fields>; }
-keep class dev.k9o.gate.DeleteMfaMethodResult { <fields>; }
-keep class dev.k9o.gate.MfaResident { <fields>; }
-keep class dev.k9o.gate.MfaChallenge { <fields>; }
-keep class dev.k9o.gate.PasswordResetRequestBody { <fields>; }
-keep class dev.k9o.gate.PasswordResetRequested { <fields>; }
-keep class dev.k9o.gate.RequestPasswordResetResult { <fields>; }
-keep class dev.k9o.gate.PasswordResetRedeemBody { <fields>; }
-keep class dev.k9o.gate.RedeemPasswordResetResult { <fields>; }
-keep class dev.k9o.gate.InvitationRedeemBody { <fields>; }
-keep class dev.k9o.gate.InvitedUser { <fields>; }
-keep class dev.k9o.gate.RedeemInvitationResult { <fields>; }
```

[↑ Back to Contents](#contents)

### 2. Choose the right package

| Package | Use it when you are… | Registry | Source |
| --- | --- | --- | --- |
| `dev.k9o:core-kotlin` | Calling the platform from an Android or Kotlin app as a signed-in user. | [Maven Central](https://central.sonatype.com/artifact/dev.k9o/core-kotlin) | [sdk-kotlin](https://github.com/k9o-platform/sdk-kotlin) |
| `dev.k9o:gate` | Signing users in: sign in, refresh and sign out. | [Maven Central](https://central.sonatype.com/artifact/dev.k9o/gate) | [sdk-kotlin](https://github.com/k9o-platform/sdk-kotlin) |
| `dev.k9o:kibo-vault` | Storing, listing and revealing secrets in the vault. | [Maven Central](https://central.sonatype.com/artifact/dev.k9o/kibo-vault) | [sdk-kibo-kotlin](https://github.com/k9o-platform/sdk-kibo-kotlin) |

[↑ Back to Contents](#contents)

### 3. Quick start

Gate functions are `suspend` functions. Call them from a coroutine, for example `lifecycleScope.launch { ... }`.

#### Sign in

```kotlin
import dev.k9o.gate.GateClient
import dev.k9o.gate.KeystoreTokenStore

val gate = GateClient(
    orgBaseUrl = "https://acme.api.k9o.dev",
    projectSlug = "my-project",
    tokenStore = KeystoreTokenStore(applicationContext),
)

val result = gate.signIn(email = "user@example.com", password = "password")
println(result.user.id)
println(result.session.expiresAt)
```

```text
eu_8fK2mXpQ
2026-01-01T12:00:00Z
```

`signIn` saves the refresh token in the token store.

`signIn` first asks the project which region holds the email: one extra request that carries only the email. The SDK sends the password only to a region host of your own organization and apex, and otherwise to the base URL. Nothing from that step is cached, apart from a note of which region issued the session so that refresh and sign-out go to the same place. A `429` or `503` from that step is raised as the usual `GateError` (`GateError.RateLimited` or `GateError.RegionUnavailable`) and is safe to retry. If the project's locate step answers 404, the client uses the base address.

#### Organization address

**The address**

- `orgBaseUrl` is your organization's address, `https://<org>.api.k9o.dev`. It is optional when you pass `orgSlug`.
- Pass `orgSlug = "acme"` to use your organization's host, `https://acme.api.k9o.dev`.
- A full organization address or a custom domain in `orgBaseUrl` is used as given, and `orgSlug` is then ignored for the address.

**Construction errors**

- With neither `orgBaseUrl` nor `orgSlug`, construction throws `K9OGateConfigException` (an `IllegalArgumentException`) with `code` `K9O_INVALID_BASE_URL` and `context` `{ field: "baseUrl" }`.
- A malformed `orgSlug` throws it with `code` `K9O_INVALID_FIELD_VALUE` and `context` `{ field: "orgSlug", slug }`.

**The short address**

- That short address does not accept requests that carry a body or credentials, so the client follows it: on the first request it sends one `HEAD` to the address, with no credentials and no default headers, learns the regional address, and sends every request there.
- The answer is kept for the life of the client. If that first `HEAD` fails because of the network, nothing is kept and the next request asks again.

**The regional address**

- You can use the regional address instead, `https://<org>.api-de01.k9o.dev`.
- It is used as given, with no extra request, as are `localhost`, IP addresses and any other host.
It is used as given, with no extra request, as are `localhost`, IP addresses and any other host.

#### Plain http

`GateClient` refuses a `orgBaseUrl` that starts with `http://` unless the host is loopback (`localhost`, `127.0.0.1`, `[::1]` or a name ending in `.localhost`). It throws ``K9OGateConfigException`` with code `K9O_INVALID_BASE_URL` and sends nothing. Use an `https://` address: credentials and tokens would otherwise travel unencrypted.

An install that serves only plain http, such as an air-gapped one inside a trusted network, opts in with the environment variable `K9O_ALLOW_INSECURE_HTTP=1` (or `true`; any other value is off) or with `allowInsecureHttp = true` on `GateClient`. The option wins over the environment in either direction, so `allowInsecureHttp = false` turns the environment's opt-in off for that client. With the opt-in on, the SDK prints one warning per process per host to standard error. No host list is built in: the opt-in is the only way to use plain http off loopback.

```kotlin
val client = GateClient(orgBaseUrl = "http://acme.api.internal.example", projectSlug = "my-project", allowInsecureHttp = true)
```

The client follows redirects itself, never OkHttp.

**Which redirects**

- It follows only 301, 302, 303, 307 and 308, up to 5 hops.
- A redirect from https to http is refused, even to loopback.
- A redirect to another origin is refused before anything is sent there, and a same-origin redirect is followed within the same 5 hops with the credentials kept.
- A `Location` that carries a user name or password is refused.

**Exceptions**

- The one exception is the public storage read, which no gate call makes: its one hop to a presigned object URL is followed as a GET with no body and no credential headers.
- The home-region `308` of the push-device routes keeps its own rule.

**Refusals**

- Each refusal is a `GateError.Network` coded `K9O_REDIRECT_REFUSED` that names the status and the target origin only.

#### Custom transport

A transport you supply MUST NOT follow redirects: it returns a 3xx answer as it is, and the SDK applies the redirect rules itself. This is the `OkHttpClient` you pass: the SDK switches its redirect following off on a copy. An interceptor of yours MUST NOT follow a redirect or change the origin of a request. A transport that follows anyway has already sent the request, with its credential and body, to the redirect target; a check made afterwards only withholds the answer.

#### Refresh and sign out

`refreshToken()` reads the stored refresh token and returns a new access token, the next refresh token and the access token's expiry.
Each refresh replaces the refresh token: the one you sent stops working. The client saves the new one to the token store before `refreshToken()` returns, and it refreshes one at a time, so calls made together share one request and a token is never sent twice.

```kotlin
val refreshed = gate.refreshToken()
println(refreshed.expiresAt)

val revoked = gate.signOut()
println(revoked)
```

```text
2026-01-01T13:00:00Z
true
```

`signOut()` clears the stored refresh token. It returns `true` when a live session was revoked.

#### Session lifetime

Three settings control how long an end user's session lasts. A project administrator sets them for the project in the Console, under the project's Gate settings, Sessions. The values below are the defaults, and each has a range:

| Setting | Default | Range |
|---|---|---|
| Access token lifetime | 30 minutes | 5 to 60 minutes |
| Sign out after inactivity | 30 days | 1 hour to 90 days |
| Maximum session length | 90 days | 1 hour to 365 days |

Refresh is where the limits are checked. Inactivity counts from the last successful refresh, so it is measured to within one access-token lifetime. A refresh token never outlasts either limit. A changed setting applies to existing sessions at their next refresh, and a shorter maximum ends the sessions already past it.

**Refresh tokens**

- **A refresh token works once.** Each refresh answers a new refresh token and the old one stops working.
- Sending an old one again counts as a replay: the gateway ends the session, and `refreshToken()` throws `GateError.Unauthenticated` with `status` 401 and `sessionEndReason` `"replay"`. The new token then fails the same way, with `"revoked"`.
- The client clears the token store on any of these, and the user must sign in again.
- **Keep your own refresh token only if you must.** If your app keeps a copy outside the token store, replace it with the `refreshToken` that each refresh returns, and never refresh from two places at once.

**Why a session ended**

- **A session that has ended says why.** `sessionEndReason` is `"inactive"` (past the sign-out-after-inactivity limit), `"max_length"` (past the maximum session length), `"revoked"` (signed out, ended by a password reset, or ended by `revokeAllSessions`) or `"replay"` (see above). It is kept when `errors` is `"redacted"`.
- A token the gateway does not know, or one for a locked user, throws `GateError.InvalidCredentials` and also clears the store.
- **A session that has passed a limit is refused.** The refresh answers 401 `K9O_SESSION_EXPIRED`, and `context.reason` is `inactive`, `max_length`, `revoked` (after sign-out) or `replay` (a used refresh token sent again). Send the user through sign-in again.

**Signing out**

- **`signOut` ends this device's session.** It revokes the session that the stored refresh token belongs to. The same user's sessions on other devices stay valid.
- **`revokeAllSessions(accessToken)` ends every session of the user.** Pass the access token that `signIn` or `refreshToken` returned, not a refresh token.
- It ends the user's sessions on every device, this one included, deletes the stored refresh token and returns how many sessions ended. Each ended session's next refresh is refused with `K9O_SESSION_EXPIRED`; `GateError.sessionEndReason` is `"revoked"`.
- An operator's token is refused with `K9O_TRUST_ZONE_VIOLATION` (403), and a token issued for another project with `K9O_PROJECT_SCOPE_MISMATCH` (403). The stored token is left as it was when the call fails.
- Access tokens already issued keep working until they expire, so drop yours too.
- **An access token outlives sign-out.** One that was already issued keeps working until it expires, up to the access token lifetime you set, because it carries no session id and Gate keeps no list of revoked access tokens. The exception is a user who is no longer active: a locked or erased user's access tokens are refused at once.

**Password reset and erasure**

- **A password reset ends every existing session of that user.** The session the reset itself opens stays.
- Erasing a user locks them and revokes every session; an administrator's reset of a user's second factor also revokes every session.

#### Passkeys, authenticator apps, password reset and invitations

These calls carry data between your app and the gateway. They do not call the platform's passkey API or draw a QR code: you pass the passkey options to the platform and the credential it makes back to the gateway.

| Call | Sends the bearer token | Answer |
| --- | --- | --- |
| `passkeys.register.begin(bearerToken)` | the end user's access token | `PasskeyOptions` (`challenge`, `json`) |
| `passkeys.register.finish(responseJson, bearerToken, label)` | the end user's access token | `passkey.id`, `passkey.credentialId` |
| `passkeys.signIn.begin(email)` | no | `PasskeyOptions` |
| `passkeys.signIn.finish(responseJson)` | no | `session` |
| `signUp(email, password, displayName)` | no | `user`, never a session; see [Sign-up and one-time codes](#sign-up-and-one-time-codes) |
| `email.verify(email, code, password)` | no | `verified` |
| `passwordless.requestOtp(email, purpose)` | no | `otp.id`, `otp.expiresAt`, and `debugCode` on a test deployment |
| `passwordless.verifyOtp(email, code, purpose)` | no | `session` (its refresh token is stored), or an `mfa` challenge and no session |
| `passwordless.requestNativeMagicLink(email, clientId, redirectUri, store)` | no | `magicLink.sent`, `magicLink.expiresAt`; see [Native magic link](#native-magic-link) |
| `passwordless.completeNativeMagicLink(url, clientId, store)` | no | `Redeemed` (`session` or `mfa`), or `Refused` with no gateway call |
| `mfa.challenge(challengeId, code, resident)` or `mfa.challenge(mfa, code)` | no | a `session`; the client does not store its refresh token |
| `mfa.totp.enroll(bearerToken, label)` | the end user's access token | `factor.id`, `factor.secret`, `factor.uri` |
| `mfa.totp.confirm(factorId, code, bearerToken)` | the end user's access token | `factor`, and a `session` for the first authenticator |
| `mfa.methods.list(bearerToken)` | the end user's access token | `methods`: `id`, `type`, `label`, `verifiedAt`, `createdAt` |
| `mfa.methods.rename(methodId, label, bearerToken)` | the end user's access token | the factor: `id`, `type`, `label`, `verifiedAt`, `createdAt` |
| `mfa.methods.delete(methodId, bearerToken)` | the end user's access token | `deleted` |
| `passwordReset.request(email)` | no | `reset.requested` |
| `passwordReset.redeem(token, newPassword)` | no | a `session`, or an `mfa` challenge and no session |
| `invitations.redeem(token, password, displayName)` | no | `user`, `session` |
| `verifySession(token, bearerToken)` | your backend's bearer token | `valid` with `claims`, or `valid = false` with a `reason` |

`PasskeyOptions.json` is the complete options object as a JSON string, the form a Credential Manager request takes as `requestJson`. `responseJson` is the credential the platform returns, as a JSON string (`registrationResponseJson` or `authenticationResponseJson`).
The calls do not store a refresh token; pass `session.refreshToken` to `refreshToken(...)` or keep it yourself.

```kotlin
val options = gate.passkeys.signIn.begin("user@example.com")
// Pass options.json to the platform's passkey API, then send the credential it returns:
val result = gate.passkeys.signIn.finish(credentialJson)
println(result.session.expiresAt)
```

**Password reset and session check**

- `passwordReset.request` answers the same whether or not the email has an account, and a deployment without a mail relay answers 503 `EMAIL_NOT_CONFIGURED`.
- `verifySession` answers `valid = false` for an invalid or expired token, a token for another project, or an end user who is no longer active; that is an answer, not an error.

**`mfa.challenge`**

- `mfa.challenge` finishes a sign-in that answered an `MfaChallenge`, from any door, with the person's current authenticator code.
- The code goes to `resident.origin`, and only after the SDK has checked that origin: `https` with no port, path, query or user info, and a regional gateway host of the same organization with the region code in `resident.region`.
- Any other origin throws `K9OGateConfigException` with code `K9O_INVALID_FIELD_VALUE` (context `field` `resident`) before anything is sent, and so does a `challengeId` outside 16 to 128 characters or a `code` outside 4 to 10.
- A wrong code, or a challenge that is expired, used or out of its 5 tries, throws `GateError.InvalidCredentials`; repeated wrong codes throw `GateError.RateLimited` for 15 minutes.
- No error carries the code or the challenge id.

`mfa.totp.confirm` throws `GateError` with code `K9O_STEP_UP_REQUIRED` (401) when an authenticator is added without the recent step-up or sign-in it needs, `K9O_STATE_CONFLICT` (409) over the cap of 2 authenticator apps, and `GateError.InvalidCredentials` on a wrong code.

A label is trimmed, 1 to 64 characters (at most 256 UTF-8 bytes), has no control or bidirectional-override characters, and is unique among the user's factors. These rules apply to `mfa.methods.rename`, to the `label` of `mfa.totp.enroll` (default `Authenticator app`) and to that of `passkeys.register.finish` (default `Passkey`). `rename` throws `GateError` with code `K9O_STATE_CONFLICT` (409, reason `label_taken`), `K9O_INVALID_FIELD_VALUE` (400) or `K9O_NOT_FOUND` (404), and `GateError.RateLimited` (429) over 10 renames, refilling one per minute.

`mfa.methods.delete` sends no request body; the route declares none, so a code cannot be sent with it. When the gateway wants a recent step-up first, the call throws `GateError` with code `K9O_STEP_UP_REQUIRED` or `K9O_MFA_REQUIRED`.

#### Sign-up and one-time codes

No bearer token is sent on these calls.

```kotlin
// 1. Create the account. The answer is the user and never a session, whether or not the address was already held.
val created = gate.signUp(email = "ada@example.test", password = password, displayName = "Ada")

// 2. The person types the six-digit code from the email; send it with the password the sign-up chose.
gate.email.verify(email = "ada@example.test", code = code, password = password)

// 3. Sign in. Or skip the password: ask for a one-time code and verify it.
gate.passwordless.requestOtp(email = "ada@example.test")
val result = gate.passwordless.verifyOtp(email = "ada@example.test", code = codeFromEmail)
val session = result.session ?: gate.mfa.challenge(result.mfa!!, authenticatorCode).session
println("Output: ${result.verified}")
```

```text
Output: true
```

**`signUp`**

- `signUp(email, password, displayName)` answers the same for a new address and a held one; the SDK adds nothing that tells them apart, stores nothing, and returns the `user` only.
- The person confirms the address with `email.verify`, then signs in.
- Nothing is checked before `signUp` is sent: the password policy, the address and the display name are the gateway's to refuse (`K9O_INVALID_FIELD_VALUE`, 400).

**`email.verify`**

- `email.verify(email, code, password)` checks before it sends, in this order: `email` (3 to 254 characters with an `@`, reason `email_invalid`), `code` (six digits, `code_format`) and `password` (1 to 1,024 UTF-16 code units, `password_length`).
- A refusal is a `K9OGateConfigException` with code `K9O_INVALID_FIELD_VALUE` and context `field` and `reason`, thrown before any request.
- A wrong code or password, an expired or used code, or no sign-up waiting for the address throws `GateError.InvalidCredentials`, and too many wrong tries `GateError.RateLimited`.

**Passwordless codes**

- `passwordless.requestOtp(email, purpose)` and `passwordless.verifyOtp(email, code, purpose)` ask the project which region holds the email first, like `signIn`.
- `purpose` (see `OtpPurpose`) is left out by default, and the gateway then uses `signin`, the only purpose whose `verifyOtp` signs the person in; send the same `purpose` to both.
- For `signin`, `verifyOtp` stores the session's refresh token in the token store, or, when the account has a confirmed authenticator, answers an `mfa` challenge and no session and stores nothing: finish it with `mfa.challenge(result.mfa, code)`. An answer with both a session and an `mfa` throws `GateError.Decoding`.
- `methodsRemoved = true` means the person's set-up sign-in methods were removed with this first proof: show them a notice.
- `requestOtp` returns `debugCode` only on a test deployment that sends it back; the SDK never logs or stores it.

**No secrets in errors**

- No error these calls throw carries the password or the code, whatever the server or the network layer sent back.
- The SDK never logs or stores a code or a password.

#### Native magic link

A magic link that signs the person in inside your app. The link is bound to this app on this device the way a PKCE sign-in is: `requestNativeMagicLink` makes a secret verifier (32 bytes from `SecureRandom`, base64url, 43 characters), sends only its S256 challenge (there is no `plain`), and keeps the verifier, together with the origin the send went to, in a `NativeMagicLinkStore`. The emailed link is `<redirectUri>#t=<token>`: the token is in the URL fragment, which no server sees. No bearer token is sent.

```kotlin
// A store over Android Keystore-backed storage. Use the SAME store for both calls.
val links = KeystoreNativeMagicLinkStore(applicationContext)

// 1. Ask for the link. redirectUri is one of the app's registered redirects (an App Link on the project's Gate host, or your custom scheme).
gate.passwordless.requestNativeMagicLink(
    email = "ada@example.test",
    clientId = "k9o_cli_EXAMPLEnativeapp0001",
    redirectUri = "com.example.portal:/auth/callback",
    store = links,
)

// 2. When the OS opens the app with the link, pass the URL exactly as you got it (intent.data.toString()).
when (val r = gate.passwordless.completeNativeMagicLink(url, "k9o_cli_EXAMPLEnativeapp0001", links)) {
    is CompleteNativeMagicLinkResult.Redeemed -> {
        val session = r.session ?: gate.mfa.challenge(r.mfa!!, authenticatorCode).session
    }
    is CompleteNativeMagicLinkResult.Refused -> showMessage(r.errorDescription) // malformed_link or verifier_missing
}
```

**The entry store**

- `KeystoreNativeMagicLinkStore(context)` keeps the entry (`NativeMagicLinkEntry(verifier, origin)`) with `EncryptedSharedPreferences` (AES-256-GCM, key in the Android Keystore), in its own file, `shared_prefs/k9o_gate_magic_link.xml`, apart from the refresh token.
- The verifier and the origin are written as one value under one key, never as two items.
- It holds one entry: a new request replaces it, so only the newest link opens on this device.
- A value that cannot be read or decoded counts as no entry and is deleted.
- To use your own storage, implement `NativeMagicLinkStore` (`put(entry)`, `get(): entry?`, `remove()`) and write the verifier and the origin together.

**Backup**

- The Keystore key stays on the device, so a copy of `k9o_gate_magic_link.xml` restored onto another device could not be read, and a copy kept in a backup is a copy of a secret.
- If your app allows backup (`android:allowBackup`), exclude that one file, in both the `android:fullBackupContent` rules (API 30 and lower) and the `android:dataExtractionRules` (API 31 and later), for cloud backup and device transfer: `<exclude domain="sharedpref" path="k9o_gate_magic_link.xml"/>`. The library cannot do this for your app.
- `InMemoryNativeMagicLinkStoreForTestsOnly` is for tests and is not secure storage.

**`requestNativeMagicLink`**

- It checks `email` (3 to 254 characters with an `@`, `email_invalid`), `clientId` (1 to 255, `client_id_invalid`) and `redirectUri` (1 to 2,048, `redirect_uri_invalid`) first; a refusal is a `K9OGateConfigException` with code `K9O_INVALID_FIELD_VALUE` and context `field` and `reason`, and nothing is sent or stored.
- It then asks the project which region holds the email, like `requestOtp`, makes the verifier, stores it, and sends. If the send fails for any reason, the verifier is deleted.
- A redirect that is not registered throws `GateError.Unknown` with code `K9O_GATE_REDIRECT_NOT_ALLOWED` (400), and too many links for an address `GateError.RateLimited`.
- The answer is the same for an address the project does not know; `debugLink` is set only by a test deployment, and the SDK never logs or stores it.

**`completeNativeMagicLink`**

- It reads the token from the URL fragment `t` only: a `t` in the query or the path is never read.
- Two cases make no gateway call and return `Refused`: `malformed_link` (no usable `t`; the store is not touched) and `verifier_missing` (this device holds no verifier because the link was requested elsewhere or the app was reinstalled; `errorDescription` tells the person to request a new link on this device).
- Otherwise it sends the token and the verifier once, to the origin the send went to (the entry's origin: the located region origin, or your configured base when there was no usable locate answer), with no locate request, and returns `Redeemed`.
- `Redeemed` holds a `session` (its refresh token is saved to the token store, like `verifyOtp`, and that origin is remembered for its refresh and sign-out), or an `mfa` challenge and no session: finish it with `mfa.challenge(r.mfa, code)`.
- `methodsRemoved = true` means set-up sign-in methods were removed with this first proof: tell the person.

**Where the origin comes from**

- The origin comes only from your configuration and the locate answer, never from the link: extra `origin`, `host` or `redirect` parameters, or the link's own host, change nothing.
- At `completeNativeMagicLink` the stored origin must be your configured base, or a regional gateway host of the same organization (https, no port, path, query or user info, the region code in the host, in its canonical lowercase form without a trailing slash).
- Anything else counts as no verifier: the entry is deleted and the result is `verifier_missing`, with no request.

**When the verifier is deleted or kept**

- The verifier is deleted when the gateway answers and when it refuses with a 4xx other than 429 (`GateError.InvalidCredentials` for a link that is wrong, expired, used, or not requested by this app and device).
- It is kept after a network error, a 5xx or a 429, so the person can open the link again.

**Parsing the URL**

- `parseNativeMagicLinkUrl(url)` is the pure URL step: the token is the one `t` part of the fragment, 1 to 512 characters of `A-Z a-z 0-9 - _`, taken as written with no percent-decoding.
- It returns `NativeMagicLinkParseResult.Token` or `Malformed`.
- No error carries the token, the verifier, the challenge or the opened URL, whatever the server or the network layer sent back, and the SDK never logs them.

#### Push devices

A signed-in end user registers the device's push token so the project can send to it. Every call takes the end user's access token as `bearerToken`; a project member's token is refused with `K9O_TRUST_ZONE_VIOLATION`.

```kotlin
val device = gate.devices.register(
    RegisterDeviceInput(
        app = "storefront-android",
        platform = "android",
        service = "fcm",
        token = tokenFromFirebase,
    ),
    accessToken,
)
println("${device.deviceId} ${device.service}")

// Firebase gave the app a new token.
gate.devices.refresh(device.deviceId, RefreshDeviceInput(newTokenFromFirebase), accessToken)

val mine = gate.devices.list(accessToken)
println("${mine.size} device")

// At sign-out.
gate.devices.remove(device.deviceId, accessToken)
```

```text
dvc_7Hq2Lk9Xw4Rt fcm
1 device
```

**Registering**

- `register(RegisterDeviceInput(app, platform, service, token, environment), bearerToken)` answers the existing record when the same token is already registered for that app, platform and service. A token held by another end user moves to the caller.
- `app` is a lowercase slug you choose: `^[a-z][a-z0-9-]{0,62}$`. `platform` is `ios` or `android`.
- `service` is `apns` (iOS only: even-length hex, 64 to 200 characters, with `environment` `sandbox` or `production`) or `fcm` (100 to 4,096 characters of letters, digits, `_`, `:` and `-`, with no `environment`). An android device takes `fcm` only.

**Checks before sending**

- The SDK checks these before it sends. A value that fails throws `K9OGateConfigException` with code `K9O_INVALID_FIELD_VALUE` and `context` of `{field, reason}` (`service_unknown`, `token_format`, `app_invalid`, `platform_unknown`, `service_platform_mismatch`, `environment_required`, `environment_not_fcm`), and nothing is sent.
- A device id or project slug that is empty, over 68 (device id) or 63 (slug) characters, `.` or `..` (also as `%2e`) is refused with `reason` `required`, `too_long` or `dot_segment`.
- Every id is percent-encoded as one path segment.

**What is kept private**

- No error these calls throw carries the push token or the end user's access token: not the refusals, and not a `GateError` whatever the server sent back.
- `RegisterDeviceInput` and `RefreshDeviceInput` print `token=[removed]` in `toString()`.
- A `Device` is `deviceId`, `app`, `platform`, `service`, `environment` (null for `fcm`), `registeredAt` and `lastRefreshedAt`; the token is never returned.
- `refresh` takes a token in either service's format and keeps the record, its id and its app.

**Gateway answers**

- The gateway answers 422 `K9O_MESSAGING_PUSH_PAYLOAD_INVALID` (`context` of `field` and `reason`), 429 `GateError.RateLimited` (`context["reason"]` is `push_device_calls`: 30 registrations and refreshes an hour for each end user), 410 `K9O_USER_FIELD_DEK_SUBJECT_ERASED` (the end user was erased), 503 `K9O_KEY_SERVICE_UNAVAILABLE` (retry shortly) and 404 `K9O_MESSAGING_DEVICE_NOT_FOUND` (an unknown device, or another end user's).
- All but 429 arrive as `GateError.Unknown` with that `code`.

**Limits**

- A project keeps at most 10 devices for one app and end user; the 11th replaces the oldest.
- A device not refreshed in 90 days is removed, so refresh on each launch.

**Home region**

- These routes answer only at the project's home region. From another region the gateway answers `308` with the home host.
- The client follows it once, to your organization's regional gateway host over https, for the same path, and sends the token there.
- Any other redirect is refused with `GateError.Network` and code `K9O_REDIRECT_REFUSED`; every other route follows the redirect policy described under Plain http, which refuses a redirect to another origin.

[↑ Back to Contents](#contents)

## B. Sessions

### 4. Sign in through the Gate host (OAuth)


An app can send the end user to the project's own sign-in page on its Gate host, instead of drawing a password or passkey form itself. This is OAuth 2.0 authorization code with PKCE for a public client: there is no client secret, no `scope` and no ID token. `OAuthClient` runs the whole flow. It opens no browser and adds no dependency for one: you pass a suspend function that does.

```kotlin
import dev.k9o.gate.KeystoreTokenStore
import dev.k9o.gate.OAuthClient

val auth = OAuthClient(
    gateOrigin = "https://k3v7q2mxa4b6c8de.gate-de01.k9o.dev",
    apiBaseUrl = "https://acme.api-de01.k9o.dev",
    projectSlug = "member-portal",
    projectId = "prj_01j9x2k4m7",
    clientId = "app_7Hq2Lk9Xw4Rt",
    redirectUri = "com.example.portal:/oauth/callback",
    store = KeystoreTokenStore(applicationContext),
    browser = { authorizeUrl, _ -> OAuthRedirect.open(activity, authorizeUrl) },
)

val session = auth.signIn()
println("${session.sub} ${session.groups.joinToString(",")}")

val accessToken = auth.getAccessToken()
auth.signOut()
```

```text
eu_01j9x2k4m7 staff
```

- `gateOrigin` is the project's Gate origin, shown in the Console on the project's Gate integration page. `GET /@<project>/gate/integration` also returns it, to a project member only, so an end-user app takes it as configuration. It must be `https`.
- `clientId` and `redirectUri` come from the project's end-user apps. `redirectUri` must be one of the app's registered redirects, exactly. A mobile app registers a `native` app with a private-use scheme such as `com.example.portal:/oauth/callback`.
- `browser` is `suspend (authorizeUrl: String, redirectUri: String) -> String?` (the type `OAuthBrowser`). It opens the URL in the system browser and returns the full URL the browser came back to, or `null` when the user closed it. A browser that throws counts as closed. The example below uses a Custom Tab.
- `store` is a `TokenStore` that keeps one opaque string (the session record, which holds a refresh token): `KeystoreTokenStore` keeps it in `EncryptedSharedPreferences`. It uses the same storage slot as the password sign-in's refresh token, so give the OAuth client a store of its own and do not use one `KeystoreTokenStore` for both flows. Use one client per store: each refresh replaces the refresh token. `InMemoryTokenStoreForTestsOnly` exists for tests only: it keeps the session in a variable that any code in the process can read.
- `httpClient` is the `OkHttpClient` for the token, revoke and key-set requests. The client turns off its redirects and cookies for these requests; an interceptor you add still sees them, so do not add one that logs request or response bodies.

What the client checks:

**The callback**

- The callback must be on `redirectUri` exactly, carry each parameter once, carry `iss` equal to the Gate origin (RFC 9207), and carry the `state` this sign-in made.
- Response parameters in the fragment are refused.
- Any failure is an `OAuthError.CallbackRefused` with `context` of `{field: "callback", reason}`, and nothing is sent.
- An `error` callback, once its `iss` and `state` pass, is an `OAuthError.Authorization` whose `error` is the RFC 6749 code (`access_denied`, `invalid_request`, ...), or `unknown`.
- A closed browser is an `OAuthError.Cancelled`.

**A cancel right after the browser opens usually means the app is not set up**

- If the sign-in page never shows and the browser comes straight back as an `OAuthError.Cancelled` (reason `cancelled`), check that the client id is the app's `app_...` id and that the redirect URI is registered for that app exactly as you pass it.
- The Gate host answers an unknown app or an unregistered redirect with a static error page and no redirect, so the SDK sees only a closed browser.
- Pass `browserTimeoutMs` (milliseconds, `null` by default) to stop waiting for a browser that never answers: `authorize` then throws `OAuthError.Cancelled` with reason `timeout`.

**Random source**

- `state` and the PKCE verifier come from `SecureRandom`.
- Without a working random source, sign-in does not start (`OAuthError.RandomUnavailable`).

**Access token verification**

- Every access token is verified before it is handed out, with the SDK's own code (`java.security` supplies the SHA-2 digests) and no other library: its signature against `GET <apiBaseUrl>/@<projectSlug>/auth/jwks`, `aud` against `projectId`, `exp`, and `app_id` against `clientId`.
- `iss` is checked against the region API issuer, `https://api-<region>.<apex>` (derived from `apiBaseUrl` and the region in `gateOrigin`; set `tokenIssuer` when your hosts have another shape).
- It is never compared with the Gate origin: the discovery `issuer` and the callback `iss` are the Gate origin, and access tokens carry the API issuer.

**Algorithm and key**

- The token's `alg` must be `EdDSA`, `RS256` or `ES256`; `none` and every other value are refused before a key is looked at.
- The key is the one in the key set whose `kid` equals the token's: a `kid` that names no key is refused, even when the set has one key.
- The key's own `alg`, `use` and `key_ops`, its type and its curve must fit the token's `alg`, an RSA key must be 2048 bits or more, and an EC point must be on the curve.
- An `ES256` signature must be the 64-byte `R || S` form of a JWS.
- An `RS256` signature must be as long as the key's modulus and decode to exactly the one block that is right for the token; a signature whose DigestInfo leaves out the NULL is refused.
- All three are verified in the SDK's own code on every platform, so the answer does not depend on the device's security provider.

**A rejected token**

- A token that fails a check other than expiry ends the session: the store is cleared, the refresh token is revoked, and `OAuthError.SignInAgain` is thrown with reason `TOKEN_REJECTED` and `context["failure"]` naming the check: `INVALID_SIGNATURE`, `ISSUER_MISMATCH`, `AUDIENCE_MISMATCH`, `EXPIRED`, `NOT_YET_VALID`, `ALGORITHM_NOT_ALLOWED`, `NO_MATCHING_KEY`, `KEY_ALGORITHM_MISMATCH`, `ALGORITHM_UNAVAILABLE`, `MALFORMED`, `APP_MISMATCH` or `CLAIMS_SHAPE`.

**Redirects and scope**

- No redirect is followed from the token, revoke or key-set endpoint (any 3xx is refused with `OAuthError.Protocol`).
- `scope` is never sent.

Sessions and refresh:

**Reading the session**

- `getSession()` returns an `OAuthSession` (`accessToken`, `expiresAt`, `sub`, `sid`, `appId`, `groups`, `roles`, `authTime`, `amr`), or `null` when signed out.
- `groups` and `amr` are empty when the token carries none.
- `getAccessToken()` returns the token alone.
- Both refresh first when the token expires within `refreshSkewSeconds` (60).
- `OAuthSession.toString()` leaves the token out.

**Refresh**

- A refresh is single-flight: callers that need a token while a refresh is running wait for that one request, and all of them get its result or the same error.
- Each refresh replaces the refresh token, and the new one is saved before the call returns. A used refresh token sent again ends the session at the Gate host.
- A 429 is waited out once, for up to `maxRetryAfterSeconds` (60), and sent again with the same refresh token: the Gate host answers 429 before it reads the token. A longer wait is an `OAuthError.RateLimited` with `retryAfterSec`.

**When a refresh is uncertain**

- A 5xx, a timeout, a lost connection or an unreadable 200 is an `OAuthError.RefreshUncertain`, and the client does not retry.
- The request may have reached the Gate host and rotated the token, and the stored token is the old one; sending it again would then be a replay, which ends the session.
- Call `refresh()` again when the app chooses to, for example when the network is back; when the first request did rotate the token, that call throws `OAuthError.SignInAgain`.

**Sign-in again and sign-out**

- `OAuthError.SignInAgain` is terminal: the store is already cleared. Its `reason` is `NOT_SIGNED_IN`, `INVALID_GRANT` (the code or refresh token was refused: expired, revoked, ended, or a replay), `TOKEN_REJECTED`, or `SIGNED_OUT` (`signOut()` ran while the request was in flight).
- `signOut()` clears the store first, then revokes the refresh token at the Gate host. It returns `false` when the Gate host did not confirm the revocation.
- Access tokens already issued stay valid until they expire.

**Errors carry no secrets**

- No error, `toString()` or message carries a code, verifier, state, access token, refresh token or callback query.
- No `OAuthError` has a cause: what a server, a store or a network layer said is not passed on.
- A configuration mistake throws `K9OGateConfigException` at construction, with `context` of `{field, reason}`.

`fetchAuthorizationServerMetadata(gateOrigin)` reads `<gateOrigin>/.well-known/oauth-authorization-server` and refuses metadata whose `issuer` is not the Gate origin, whose endpoints are not on that origin over https, or that lacks `code`, S256 or the `iss` callback parameter. The client itself uses the Gate host's fixed paths and does not need it.

Opening the browser with a Custom Tab. `androidx.browser` is not a dependency of this SDK; add `implementation("androidx.browser:browser:1.8.0")` to your app and register the redirect on an activity:

```xml
<activity android:name=".OAuthCallbackActivity" android:exported="true" android:launchMode="singleTask">
    <intent-filter>
        <action android:name="android.intent.action.VIEW" />
        <category android:name="android.intent.category.DEFAULT" />
        <category android:name="android.intent.category.BROWSABLE" />
        <data android:scheme="com.example.portal" android:path="/oauth/callback" />
    </intent-filter>
</activity>
```

```kotlin
import android.app.Activity
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent
import kotlinx.coroutines.CompletableDeferred

object OAuthRedirect {
    @Volatile private var pending: CompletableDeferred<String?>? = null

    /** The OAuthBrowser: opens the Custom Tab and waits for the redirect. */
    suspend fun open(activity: Activity, authorizeUrl: String): String? {
        val waiting = CompletableDeferred<String?>()
        pending = waiting
        CustomTabsIntent.Builder().build().launchUrl(activity, Uri.parse(authorizeUrl))
        return waiting.await()
    }

    /** Called by OAuthCallbackActivity with the redirect URL, and by your own code with null when the user gave up. */
    fun deliver(url: String?) {
        pending?.complete(url)
    }
}

class OAuthCallbackActivity : Activity() {
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        OAuthRedirect.deliver(intent?.dataString)
        finish()
    }
}
```

The user closing the Custom Tab sends no redirect, and Android does not tell the app. Decide when the user has given up (for example when the launching activity resumes and no redirect has arrived a moment later) and call `OAuthRedirect.deliver(null)`, so the sign-in ends with `OAuthError.Cancelled` instead of waiting. A redirect this client did not start, or one on another URL, is refused by the callback checks, never used.

[↑ Back to Contents](#contents)

### 5. Token storage

`KeystoreTokenStore` keeps the refresh token in `EncryptedSharedPreferences`, protected by a key in the Android Keystore (AES-256-GCM).
The key never leaves the device.

**The file**

- The file is `shared_prefs/k9o_gate_tokens.xml`.
- Because the key stays on the device, a copy of that file restored onto another device cannot be read, and a copy kept in a backup is still a copy of a refresh token (a live session).

**Backup**

- If your app allows backup (`android:allowBackup`), exclude the file, in both the `android:fullBackupContent` rules (API 30 and lower) and the `android:dataExtractionRules` (API 31 and later), for cloud backup and device transfer.
- Exclude the legacy plain file too, which an app that hand-rolled the old pattern may still hold until the first `save` or `load` migrates it:

```xml
<exclude domain="sharedpref" path="k9o_gate_tokens.xml"/>
<exclude domain="sharedpref" path="k9o_gate_tokens_plain.xml"/>
```

The library cannot do this for your app. The OAuth client's `store` is a `KeystoreTokenStore` too, with the same file.
To store tokens somewhere else, implement `TokenStore` and pass it as `tokenStore`.

[↑ Back to Contents](#contents)

## C. Use the token

### 6. Custom claims

Custom claims are flat keys of the form `ext.<namespace>.<name>`. `customClaim(namespace, name)` reads one.

```kotlin
import dev.k9o.gate.AccessToken

val token = AccessToken.decode(result.session.accessToken)
val partnerRole = token?.customClaim("partners", "partner_role")
println(partnerRole)
```

```text
extension_org_admin
```

`customClaims` returns every `ext.` claim keyed by its full name, for example `ext.partners.partner_role`.
`decode` does not verify the signature, so do not use it for security decisions.

[↑ Back to Contents](#contents)

## D. Troubleshoot

### 7. Errors

```kotlin
import dev.k9o.gate.GateError

try {
    gate.signIn(email, password)
} catch (e: GateError.InvalidCredentials) {
    // wrong email or password
} catch (e: GateError.RateLimited) {
    // too many attempts: safe to retry shortly
} catch (e: GateError.RegionUnavailable) {
    // the region is down: safe to retry shortly
} catch (e: GateError.Network) {
    // no connection
} catch (e: GateError.Unknown) {
    // anything else: e.code, e.statusCode, e.recommendation, e.body
}
```

Every error has a `publicMessage`: a fixed sentence chosen by status class, the same in every language. An app shows `publicMessage` to its users and logs `requestId`, the gateway's `x-k9o-request-id`, to find the request. `message`, `recommendation` and `context` are for logs. A `K9O_*` code that the SDK does not list is kept as `code` on `GateError.Unknown`; it is not collapsed into a generic error.

| Field or option | Use |
|---|---|
| `publicMessage` | The sentence to show your users. Never built from the gateway's text. |
| `requestId` | The gateway's request id, or `null` when the response had none. Log it. |
| `errors` (client option) | `"full"` (default) keeps the gateway's text on the error. `"redacted"` sets `message` to `publicMessage` and drops `recommendation`, `context` and `body`. Use it when the logs you keep must not hold gateway text. |

[↑ Back to Contents](#contents)

## E. Reference

### 8. Appendix

- [About Kilimanjaro](#81-about-kilimanjaro)

#### 8.1 About Kilimanjaro

Kilimanjaro is a developer platform with a built-in governance runtime for building and operating critical applications — the ones that carry real data, real money, and real consequences. It implements the [Sovereign Application Platform architecture](https://docs.kilimanjaro.dev/architecture/sovereign-application-platform).

Developers and AI coding agents use its APIs, SDKs, and `k9o` CLI to manage application data and identity, deploy and invoke functions and AI agents, and publish and consume real-time streams. One policy language, expressed in JSON or YAML, governs platform operations; every consequential call is identified, evaluated, and recorded in a tamper-evident audit trail.

**Core Platform Components**

- **Keep (AI Security & Governance):** Guardrails, policy enforcement, and runtime controls for AI agents.
- **Pulse (Data Intelligence & Stream Processing):** Real-time event streams, live SSE feeds, and streaming analytics.
- **Gate (Identity & Data Scoping):** Authentication, session management, and automatic user- and tenant-scoped data access.
- **Kibo (Cryptographic Keys & Secrets Management):** Secrets vault and client-side encryption, with BYOK and HYOK support for externally managed cryptographic keys.
- **Governed Database (Operational Data Engine):** Policy-governed PostgreSQL access to application data, with region-pinned data residency and cross-border access controls.

[↑ Back to Contents](#contents)
