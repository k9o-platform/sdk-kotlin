package dev.k9o.gate

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * Plain http off loopback: the one rule every client takes.
 *
 * A base URL that is `http:` and whose host is not loopback is refused when a client is built, unless the caller opts
 * in on purpose. Loopback is a string match on the host, never a DNS answer: `localhost`, `127.0.0.1`, `[::1]` and any
 * `*.localhost`. `localhost.evil.com` is not loopback, and neither is `127.0.0.2`.
 *
 * The opt-in is the environment variable [ENV] set to exactly `1` or `true`, or the client option `allowInsecureHttp`.
 * An explicit option wins over the environment in either direction. It is never stored anywhere. When it lets a
 * non-loopback http host through, one warning per process per host names the host and nothing else.
 *
 * Redirects follow one policy (see [classifyRedirect] and [execute]): only 301, 302, 303, 307 and 308 are followed, at
 * most [MAX_REDIRECTS] of them; an https to http hop is always refused; an http to http hop off loopback is refused
 * unless the opt-in is on; a redirect to another origin is refused (`K9O_REDIRECT_REFUSED`, reason `cross_origin`,
 * naming the origin only); a same-origin hop keeps every header; a `Location`
 * with a user name or password is refused. The client follows redirects itself, never OkHttp.
 * The one exception is a presigned read ([PRESIGNED_READ_ROUTES], [isPresignedReadPath] and the `presignedRead`
 * flag): its one hop to the object store is followed as a GET with no body and only a short allow-list of headers.
 */
internal object InsecureHttp {
    /** The environment variable that opts a process in to plain http off loopback. Only `1` and `true` turn it on. */
    const val ENV = "K9O_ALLOW_INSECURE_HTTP"

    /** The fixed hint on a refused base URL. It names the opt-in and carries no part of the URL. */
    const val HINT = "Use an https:// base URL. An install that serves only plain http can opt in with " +
        "K9O_ALLOW_INSECURE_HTTP=1 or the client option allowInsecureHttp = true; credentials and tokens then travel unencrypted."

    /** The error code on a refused redirect. */
    const val REDIRECT_REFUSED = "K9O_REDIRECT_REFUSED"

    /** The most redirects one request follows. */
    const val MAX_REDIRECTS = 5

    enum class Transport { ALLOWED, REFUSED, ALLOWED_WITH_WARNING }

    enum class Hop { FOLLOW_KEEP_CREDENTIALS, FOLLOW_DROP_CREDENTIALS, REFUSE }

    /** Test seam: reads the environment. */
    @Volatile internal var envLookup: (String) -> String? = { System.getenv(it) }

    /** Test seam: receives the warning. Defaults to standard error. */
    @Volatile internal var warnSink: (String) -> Unit = { System.err.println(it) }

    // Not `ConcurrentHashMap.newKeySet()`, which needs Android API 24.
    private val warned: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap<String, Boolean>())

    internal fun resetWarnings() = warned.clear()

    /**
     * Whether [host] is a loopback host by name: `localhost`, `127.0.0.1`, `[::1]` (with or without its brackets), or a
     * name ending in `.localhost` with at least one label before it. A string match only: nothing is resolved.
     */
    fun isLoopbackHost(host: String?): Boolean {
        if (host == null) return false
        val h = host.lowercase(Locale.ROOT)
        if (h == "localhost" || h == "127.0.0.1" || h == "[::1]" || h == "::1") return true
        return h.length > ".localhost".length && h.endsWith(".localhost") && !h.startsWith(".")
    }

    /** True only for the exact strings `1` and `true`. Anything else, including `yes`, `TRUE`, `0` and an empty string, is off. */
    fun parseOptIn(value: String?): Boolean = value == "1" || value == "true"

    /** The effective opt-in for one client: an explicit true or false [option] wins; null leaves it to [ENV]. */
    fun resolveOptIn(option: Boolean?): Boolean = option ?: parseOptIn(envLookup(ENV))

    /**
     * Classify a base URL. https is allowed for any host. http is allowed for a loopback host, allowed with a warning
     * for any other host when [optIn] is true, and refused otherwise. A URL that does not parse, or names another
     * scheme, is refused. Pure.
     */
    fun classifyBaseUrlTransport(baseUrl: String, optIn: Boolean): Transport {
        val u = parse(baseUrl) ?: return Transport.REFUSED
        return when (u.scheme) {
            "https" -> Transport.ALLOWED
            "http" -> when {
                isLoopbackHost(u.host) -> Transport.ALLOWED
                optIn -> Transport.ALLOWED_WITH_WARNING
                else -> Transport.REFUSED
            }
            else -> Transport.REFUSED
        }
    }

    private fun parse(url: String): HttpUrl? = url.trim().toHttpUrlOrNull()

    /** The one warning line for [host]. It names the host and nothing else. */
    fun warning(host: String): String =
        "warning: $host is reached over plain http; credentials and tokens travel unencrypted. Set up TLS where you can."

    internal fun warnOnce(host: String): Boolean {
        if (!warned.add(host.lowercase(Locale.ROOT))) return false
        warnSink(warning(host))
        return true
    }

    /** The error for a refused base URL. [host] is the host and port, never a path, query or credential. */
    fun refusal(host: String): K9OGateConfigException = K9OGateConfigException(
        code = "K9O_INVALID_BASE_URL",
        message = "Plain http to $host is refused: it is not a loopback host, so credentials and tokens would travel unencrypted.",
        context = mapOf("host" to host),
        recommendation = HINT,
    )

    private fun hostAndPort(u: HttpUrl): String {
        val h = if (u.host.contains(':')) "[${u.host}]" else u.host
        return if (u.port != HttpUrl.defaultPort(u.scheme)) "$h:${u.port}" else h
    }

    /**
     * Apply the rule to a base URL at client construction: classify it, print the once-per-host warning when the opt-in
     * lets a non-loopback http host through, and throw the refusal otherwise.
     *
     * @param option the explicit client option, or null to read [ENV]
     * @throws K9OGateConfigException `K9O_INVALID_BASE_URL`
     */
    fun checkBaseUrlTransport(baseUrl: String, option: Boolean?): Transport {
        val u = parse(baseUrl)
        if (u == null) {
            val scheme = baseUrl.substringBefore("://", "").ifEmpty { null }
            throw K9OGateConfigException(
                code = "K9O_INVALID_BASE_URL",
                message = "orgBaseUrl is not an http(s) URL" + (if (scheme != null) " (scheme \"$scheme\")" else ""),
                context = mapOf("field" to "baseUrl"),
                recommendation = "Pass scheme + host, for example \"https://acme.api.example.com\".",
            )
        }
        val verdict = classifyBaseUrlTransport(baseUrl, resolveOptIn(option))
        val host = hostAndPort(u)
        if (verdict == Transport.ALLOWED_WITH_WARNING) warnOnce(host)
        if (verdict == Transport.REFUSED) throw refusal(host)
        return verdict
    }

    // ---- Redirects ----

    /**
     * The headers a cross-origin redirect hop keeps. Everything else is dropped: Authorization, DPoP, Cookie,
     * Proxy-Authorization, X-API-Key, every X-K9O-* header and any header this list does not name. An allow-list, so a
     * credential header added later is dropped too.
     */
    internal val KEEP_HEADERS = setOf(
        "accept", "accept-encoding", "accept-language", "cache-control", "pragma",
        "if-none-match", "if-modified-since", "if-match", "if-unmodified-since", "if-range",
        "range", "user-agent", "traceparent", "tracestate", "k9o-api-version",
    )

    /** Whether a cross-origin hop drops [name]: every name that is not on the allow-list. */
    fun isCredentialHeader(name: String): Boolean = name.lowercase(Locale.ROOT) !in KEEP_HEADERS

    private fun origin(u: HttpUrl) = "${u.scheme}://${u.host.lowercase(Locale.ROOT)}:${u.port}"

    /**
     * Decide one redirect hop from [from] to [to] (both absolute). Pure. A [to] that does not parse, is not http(s) or
     * carries userinfo is refused; https to http is refused whatever the host; http to http off loopback is refused
     * unless [optIn]; otherwise the hop is followed, keeping credentials only when the origin is unchanged.
     */
    fun classifyRedirect(from: String, to: String, optIn: Boolean): Hop {
        val f = parse(from) ?: return Hop.REFUSE
        val t = parse(to) ?: return Hop.REFUSE
        if (t.username.isNotEmpty() || t.password.isNotEmpty()) return Hop.REFUSE
        if (t.scheme == "http") {
            if (f.scheme != "http") return Hop.REFUSE
            if (!isLoopbackHost(t.host) && !optIn) return Hop.REFUSE
        }
        return if (origin(f) == origin(t)) Hop.FOLLOW_KEEP_CREDENTIALS else Hop.FOLLOW_DROP_CREDENTIALS
    }

    /**
     * The decision for one hop of an ordinary call: a hop to another origin is refused instead of followed without
     * credentials. Same-origin hops decide as [classifyRedirect] does. Pure.
     */
    fun classifySameOriginRedirect(from: String, to: String, optIn: Boolean): Hop {
        val d = classifyRedirect(from, to, optIn)
        return if (d == Hop.FOLLOW_DROP_CREDENTIALS) Hop.REFUSE else d
    }

    /**
     * The routes whose answer is a redirect to a presigned object URL on another origin: the only calls that follow a
     * redirect to another origin. Each route is a list of segment patterns: `@` is one segment starting with `@` followed
     * by at least one character (a project root), `*` is one non-empty segment, `**` is one or more non-empty segments
     * (last position only), and any other entry is a literal segment.
     */
    val PRESIGNED_READ_ROUTES: List<List<String>> = listOf(
        // GET /@<projectSlug>/storage/public/<bucket>/<object key>: the public storage read.
        listOf("@", "storage", "public", "*", "**"),
    )

    /**
     * Whether a request [path] is one of [PRESIGNED_READ_ROUTES]. The query and fragment are ignored. The path must be
     * absolute with no empty segment and no `.` or `..` segment (percent-encoded or not), so an object key or slug cannot
     * turn another route into a match. The match is exact and case-sensitive. Pure.
     */
    fun isPresignedReadPath(path: String): Boolean {
        val cut = path.indexOfFirst { it == '?' || it == '#' }
        val p = if (cut >= 0) path.substring(0, cut) else path
        if (!p.startsWith("/")) return false
        val segs = p.substring(1).split('/')
        if (segs.any { seg -> seg.isEmpty() || seg.replace("%2e", ".", ignoreCase = true).let { it == "." || it == ".." } }) return false
        return PRESIGNED_READ_ROUTES.any { route ->
            val sizeOk = if (route.last() == "**") segs.size >= route.size else segs.size == route.size
            sizeOk && route.indices.all { i ->
                when (val pat = route[i]) {
                    "@" -> segs[i].length > 1 && segs[i].startsWith("@")
                    "*", "**" -> true
                    else -> segs[i] == pat
                }
            }
        }
    }

    internal const val R_NO_LOCATION = "no_location"
    internal const val R_BAD_LOCATION = "bad_location"
    internal const val R_DOWNGRADE = "downgrade"
    internal const val R_INSECURE_HTTP = "insecure_http"
    internal const val R_BODY_CROSS_ORIGIN = "body_cross_origin"
    internal const val R_LOOP = "loop"
    internal const val R_TOO_MANY = "too_many"
    internal const val R_NOT_A_REDIRECT = "not_a_redirect"
    internal const val R_CROSS_ORIGIN = "cross_origin"
    internal const val R_PRESIGNED_ONE_HOP = "presigned_one_hop"

    private fun why(reason: String) = when (reason) {
        R_NO_LOCATION -> "the response has no Location"
        R_BAD_LOCATION -> "the Location is not an http(s) URL"
        R_DOWNGRADE -> "it leaves https for plain http"
        R_INSECURE_HTTP -> "it goes to plain http off loopback"
        R_BODY_CROSS_ORIGIN -> "it would send the request body to another origin"
        R_LOOP -> "it loops"
        R_TOO_MANY -> "more than $MAX_REDIRECTS redirects"
        R_CROSS_ORIGIN -> "it goes to another origin, and this call stays on one origin"
        R_PRESIGNED_ONE_HOP -> "a presigned read follows one redirect, as a GET without a body"
        else -> "this status is not a redirect the client follows"
    }

    /** The scheme and host of [location] resolved against [base], never a path or query; null if it does not parse. */
    internal fun originOfLocation(location: String, base: HttpUrl): String? {
        val u = base.resolve(location)
        if (u != null) return "${u.scheme}://${u.host}" + (if (u.port != HttpUrl.defaultPort(u.scheme)) ":${u.port}" else "")
        val scheme = location.substringBefore(':', "").lowercase(Locale.ROOT)
        return if (location.contains(':') && scheme.matches(Regex("[a-z][a-z0-9+.-]*"))) scheme else null
    }

    /** The error for a refused redirect. It names the status and the Location's origin, never its path or query. */
    fun redirectRefusal(status: Int, locationOrigin: String?, reason: String, detail: String? = null): RedirectRefusedException = RedirectRefusedException(
        message = "The server answered $status (${if (locationOrigin == null) "no usable Location" else "Location $locationOrigin"}); " +
            "not followed: ${detail ?: why(reason)}.",
        status = status,
        context = mapOf("status" to status, "locationOrigin" to locationOrigin, "reason" to reason),
        recommendation = if (reason == R_DOWNGRADE || reason == R_INSECURE_HTTP) "Serve the redirect target over https." else null,
    )

    /** True when [target] is a regional gateway host of the same organization, family and apex as [asked]. Pure. */
    internal fun isSameOrgGatewayHost(asked: String, target: String): Boolean {
        val from = parseApiHost(asked)
        val to = parseApiHost(target)
        return from != null && to != null && to.region != null && from.orgSlug != null &&
            to.orgSlug == from.orgSlug && to.family == from.family && to.apex == from.apex
    }

    private fun isRedirect(status: Int) = status in 300..399 && status != 304

    /**
     * Send [request] to a route that answers only at the project's home region, and follow the one `308` it sends to the
     * home region's host, once. This is the only place a redirect carries the credential and the body to another origin,
     * and it does so under stricter rules than [execute]: the target must be `https`, carry no user name, password, port
     * or fragment, keep the request's path and query exactly, sit on a host other than the one asked, and satisfy
     * [isHomeHost] (the same organization's regional gateway host family). The method, headers and body are sent as they
     * were. Anything else is refused with `K9O_REDIRECT_REFUSED` before the credential or the body is sent to it: a
     * redirect that is not a `308`, a `308` that fails a rule, and a second redirect. The general policy of [execute] never
     * sees a redirect here. The caller closes the returned response.
     */
    internal fun executeHomeRegion(
        client: OkHttpClient,
        request: Request,
        isHomeHost: (asked: String, target: String) -> Boolean = ::isSameOrgGatewayHost,
    ): Response {
        val c = if (client.followRedirects || client.followSslRedirects) {
            client.newBuilder().followRedirects(false).followSslRedirects(false).build()
        } else client
        val first = c.newCall(request).execute()
        if (!isRedirect(first.code)) return first
        val status = first.code
        val loc = first.header("location")?.trim().orEmpty()
        val origin = if (loc.isEmpty()) null else originOfLocation(loc, request.url)
        first.close()
        if (status != 308) throw redirectRefusal(status, origin, R_NOT_A_REDIRECT, "only the 308 to the home region is followed")
        if (loc.isEmpty()) throw redirectRefusal(status, null, R_NO_LOCATION)
        val to = request.url.resolve(loc) ?: throw redirectRefusal(status, origin, R_BAD_LOCATION)
        if (to.scheme != "https" || to.username.isNotEmpty() || to.password.isNotEmpty() ||
            to.port != HttpUrl.defaultPort("https") || !to.fragment.isNullOrEmpty()
        ) {
            throw redirectRefusal(status, origin, R_BAD_LOCATION, "the target is not a plain https gateway host")
        }
        val sameRequest = to.encodedPath == request.url.encodedPath && to.encodedQuery == request.url.encodedQuery
        if (to.host == request.url.host || !sameRequest || !isHomeHost(request.url.host, to.host)) {
            throw redirectRefusal(status, origin, R_CROSS_ORIGIN, "the target is not this organization's home-region gateway host for the same request")
        }
        val second = c.newCall(request.newBuilder().url(to).build()).execute()
        if (!isRedirect(second.code)) return second
        val code = second.code
        val again = second.header("location")?.trim().orEmpty()
        val againOrigin = if (again.isEmpty()) null else originOfLocation(again, to)
        second.close()
        throw redirectRefusal(code, againOrigin, R_TOO_MANY, "a second redirect is not followed")
    }

    private fun isFollowed(status: Int) = status == 301 || status == 302 || status == 303 || status == 307 || status == 308

    /**
     * Send [request] and follow its redirects under the policy. Only 301, 302, 303, 307 and 308 are followed, at most
     * [MAX_REDIRECTS]. Any other 3xx except 304, a missing or unusable `Location`, a loop, a downgrade, plain http off
     * loopback without the opt-in, a body that would go to another origin and a `Location` with credentials are
     * refused with `K9O_REDIRECT_REFUSED`. A redirect to another origin is refused (`cross_origin`), naming its origin
     * only. [presignedRead] is for a presigned read ([isPresignedReadPath]): its one hop to another origin is followed as
     * a GET with no body, keeping only the allow-listed headers; a hop that would send a body is refused
     * (`body_cross_origin`), and nothing after it is followed (`presigned_one_hop`). The caller closes the returned
     * response.
     */
    internal fun execute(client: OkHttpClient, request: Request, optIn: Boolean, presignedRead: Boolean = false): Response {
        // OkHttp would follow redirects by itself, downgrades to http included, so it is told not to.
        val c = if (client.followRedirects || client.followSslRedirects) {
            client.newBuilder().followRedirects(false).followSslRedirects(false).build()
        } else client
        var cur = request
        val seen = hashSetOf(cur.url.toString())
        var hops = 0
        var leftOrigin = false
        while (true) {
            val res = c.newCall(cur).execute()
            val status = res.code
            if (status !in 300..399 || status == 304) return res
            val loc = res.header("location")?.trim().orEmpty()
            val origin = if (loc.isEmpty()) null else originOfLocation(loc, cur.url)
            res.close()
            if (!isFollowed(status)) throw redirectRefusal(status, origin, R_NOT_A_REDIRECT)
            if (loc.isEmpty()) throw redirectRefusal(status, null, R_NO_LOCATION)
            val next = cur.url.resolve(loc) ?: throw redirectRefusal(status, origin, R_BAD_LOCATION)
            val decision = classifyRedirect(cur.url.toString(), next.toString(), optIn)
            if (decision == Hop.REFUSE) {
                if (next.username.isNotEmpty() || next.password.isNotEmpty()) throw redirectRefusal(status, origin, R_BAD_LOCATION)
                throw redirectRefusal(status, origin, if (cur.url.scheme == "https") R_DOWNGRADE else R_INSECURE_HTTP)
            }
            if (leftOrigin) throw redirectRefusal(status, origin, R_PRESIGNED_ONE_HOP)
            if (decision == Hop.FOLLOW_DROP_CREDENTIALS && !presignedRead) throw redirectRefusal(status, origin, R_CROSS_ORIGIN)
            if (hops >= MAX_REDIRECTS) throw redirectRefusal(status, origin, R_TOO_MANY)
            if (!seen.add(next.toString())) throw redirectRefusal(status, origin, R_LOOP)
            hops++

            // 303, and a 301 or 302 after a POST, become a GET with no body (HEAD stays HEAD).
            var method = cur.method
            val toGet = if (status == 303) method != "HEAD" else (status == 301 || status == 302) && method == "POST"
            if (toGet) method = "GET"
            val body = cur.body
            val hasBody = !toGet && body != null && body.contentLength() != 0L
            val b = cur.newBuilder().url(next)
            if (decision == Hop.FOLLOW_DROP_CREDENTIALS) {
                // The presigned read's one hop: a GET with no body and only the allow-listed headers.
                if (hasBody) throw redirectRefusal(status, origin, R_BODY_CROSS_ORIGIN)
                if (method != "GET") throw redirectRefusal(status, origin, R_PRESIGNED_ONE_HOP)
                for (name in cur.headers.names()) if (isCredentialHeader(name)) b.removeHeader(name)
                leftOrigin = true
            }
            if (toGet) {
                b.removeHeader("content-type").removeHeader("content-length")
                b.method("GET", null)
            }
            cur = b.build()
        }
    }
}

/** A redirect the client refused: see [InsecureHttp.execute]. Mapped to the module's own error type where a request is made. */
internal class RedirectRefusedException(
    message: String,
    val status: Int,
    val context: Map<String, Any?>,
    val recommendation: String?,
) : Exception(message)
