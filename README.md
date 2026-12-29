# Kilimanjaro for Kotlin and Android

Kotlin and Android clients for Kilimanjaro: run AI inference and sign users in with Gate.

## Contents

**A. Get started**

1. [Packages](#1-packages)
2. [Install](#2-install)
3. [Quick start](#3-quick-start)

**B. Reference**

4. [Appendix: links](#4-appendix-links)
   - 4.1 [About Kilimanjaro](#41-about-kilimanjaro)

## A. Get started

### 1. Packages

| Package | Maven coordinate | What it is for | Platform |
|---|---|---|---|
| [`k9o-core`](k9o-core) | `dev.k9o:core-kotlin` | Project client with `ai.generate` and `ai.embed` | JVM 17, Android |
| [`k9o-gate`](k9o-gate) | `dev.k9o:gate` | Gate: sign users in, refresh and sign out; tokens in the Android Keystore | Android API 23+, JVM 17 |

[↑ Back to Contents](#contents)

### 2. Install

```kotlin
// build.gradle.kts
dependencies {
    implementation("dev.k9o:core-kotlin:1.6.0")
    implementation("dev.k9o:gate:1.6.0")
}
```

Add only the packages you use. Both come from Maven Central. The Kibo vault is in [sdk-kibo-kotlin](https://github.com/k9o-platform/sdk-kibo-kotlin).
They need Android API 23 or later, or JVM 17.

[↑ Back to Contents](#contents)

### 3. Quick start

```kotlin
import dev.k9o.core.K9OCore

val core = K9OCore(
    baseUrl = "https://acme.api.k9o.dev",
    projectSlug = "member-portal",
    accessToken = memberToken,
)

// suspend function: call it from a coroutine
val env = core.ai.embed(input = listOf("search_document: a"))
println(env.data.dimensions)
```

```text
768
```

Each package has its own README with a complete example and the expected output.

[↑ Back to Contents](#contents)

## B. Reference

### 4. Appendix: links

- Website: <https://kilimanjaro.dev>
- Documentation: <https://docs.kilimanjaro.dev>
- Other SDKs and the CLI: <https://github.com/k9o-platform>
- Issues and discussions: use the tabs of this repository
- License: Apache-2.0

#### 4.1 About Kilimanjaro

Kilimanjaro is a developer platform with a built-in governance runtime for building and operating critical applications — the ones that carry real data, real money, and real consequences. It implements the [Sovereign Application Platform architecture](https://docs.kilimanjaro.dev/architecture/sovereign-application-platform).

Developers and AI coding agents use its APIs, SDKs, and `k9o` CLI to manage application data and identity, deploy and invoke functions and AI agents, and publish and consume real-time streams. One policy language, expressed in JSON or YAML, governs platform operations; every consequential call is identified, evaluated, and recorded in a tamper-evident audit trail.

**Core Platform Components**

- **Keep (AI Security & Governance):** Guardrails, policy enforcement, and runtime controls for AI agents.
- **Pulse (Data Intelligence & Stream Processing):** Real-time event streams, live SSE feeds, and streaming analytics.
- **Gate (Identity & Data Scoping):** Authentication, session management, and automatic user- and tenant-scoped data access.
- **Kibo (Cryptographic Keys & Secrets Management):** Secrets vault and client-side encryption, with BYOK and HYOK support for externally managed cryptographic keys.
- **Governed Database (Operational Data Engine):** Policy-governed PostgreSQL access to application data, with region-pinned data residency and cross-border access controls.

[↑ Back to Contents](#contents)
