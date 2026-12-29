package dev.k9o.core

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * The redirect policy around an [HttpTransport] the caller passes. The SDK cannot reach into a transport of yours, so it
 * does not leave the policy to it: every request goes to it with [HttpRequest.followRedirects] false (send once, hand a
 * 3xx back as the answer), and this class follows or refuses each redirect itself, as [InsecureHttp.execute] does for
 * the default transport. A redirect to another origin is refused (`K9O_REDIRECT_REFUSED`, `cross_origin`) before
 * anything is sent there; the one hop of a presigned read is sent as a new GET with no body and only the allow-listed
 * headers; a same-origin hop is sent again with every header.
 *
 * A transport that follows a redirect itself in spite of that has already sent the request, its `authorization` header
 * and body included, to the target. When it sets [HttpResponse.finalUrl] the SDK refuses an answer from another origin;
 * when it does not, the SDK cannot see where the answer came from. A transport of yours must hand a 3xx back unfollowed.
 */
internal class CallerTransport(private val inner: HttpTransport, private val optIn: Boolean) : HttpTransport {
    override suspend fun send(request: HttpRequest): HttpResponse {
        // An extension route already asks for one send and refuses every 3xx itself.
        if (!request.followRedirects) return inner.send(request).also { checkAnswered(request.url, it.finalUrl, it.status) }
        val r = follow(request, { q -> inner.send(q).also { checkAnswered(q.url, it.finalUrl, it.status) } }, { it.status }, { it.headers }, { })
        // A transport that keeps the contract fills `bytes` for a request that is not followed; the client reads `body`.
        val bytes = r.bytes
        return if (r.body.isEmpty() && bytes != null && bytes.isNotEmpty()) {
            HttpResponse(r.status, bytes.toString(Charsets.UTF_8), r.headers, bytes, r.finalUrl)
        } else {
            r
        }
    }

    override suspend fun stream(request: HttpRequest): HttpStreamResponse =
        follow(
            request,
            { q ->
                inner.stream(q).also {
                    try { checkAnswered(q.url, it.finalUrl, it.status) } catch (e: KError) { runCatching { it.close() }; throw e }
                }
            },
            { it.status }, { it.headers }, { runCatching { it.close() } },
        )

    override suspend fun probe(url: String): String? = inner.probe(url)

    /** Refuses an answer that says it came from another origin than the one [asked]. An unreadable URL is refused too. */
    private fun checkAnswered(asked: String, finalUrl: String?, status: Int) {
        if (finalUrl == null) return
        val a = asked.toHttpUrlOrNull()
        val f = finalUrl.toHttpUrlOrNull()
        if (a != null && f != null && a.scheme == f.scheme && a.host == f.host && a.port == f.port) return
        val origin = a?.let { InsecureHttp.originOfLocation(finalUrl, it) }
        throw InsecureHttp.redirectRefusal(status, origin, InsecureHttp.R_CROSS_ORIGIN)
    }

    private suspend fun <T> follow(
        request: HttpRequest,
        open: suspend (HttpRequest) -> T,
        status: (T) -> Int,
        headers: (T) -> Map<String, String>,
        discard: (T) -> Unit,
    ): T {
        val effectiveOptIn = optIn && !request.strict
        var cur = copy(request, request.url, request.method, request.headers, request.body, request.parts, request.bytes)
        val seen = hashSetOf(cur.url)
        var hops = 0
        var leftOrigin = false
        while (true) {
            val res = open(cur)
            val st = status(res)
            if (st !in 300..399 || st == 304) return res
            val loc = headers(res).entries.firstOrNull { it.key.equals("location", ignoreCase = true) }?.value?.trim().orEmpty()
            discard(res)
            val curUrl = cur.url.toHttpUrlOrNull() ?: throw InsecureHttp.redirectRefusal(st, null, InsecureHttp.R_BAD_LOCATION)
            val origin = if (loc.isEmpty()) null else InsecureHttp.originOfLocation(loc, curUrl)
            if (st != 301 && st != 302 && st != 303 && st != 307 && st != 308) {
                throw InsecureHttp.redirectRefusal(st, origin, InsecureHttp.R_NOT_A_REDIRECT)
            }
            if (loc.isEmpty()) throw InsecureHttp.redirectRefusal(st, null, InsecureHttp.R_NO_LOCATION)
            val next = curUrl.resolve(loc) ?: throw InsecureHttp.redirectRefusal(st, origin, InsecureHttp.R_BAD_LOCATION)
            val decision = InsecureHttp.classifyRedirect(cur.url, next.toString(), effectiveOptIn)
            if (decision == InsecureHttp.Hop.REFUSE) {
                if (next.username.isNotEmpty() || next.password.isNotEmpty()) {
                    throw InsecureHttp.redirectRefusal(st, origin, InsecureHttp.R_BAD_LOCATION)
                }
                throw InsecureHttp.redirectRefusal(st, origin, if (curUrl.scheme == "https") InsecureHttp.R_DOWNGRADE else InsecureHttp.R_INSECURE_HTTP)
            }
            if (leftOrigin) throw InsecureHttp.redirectRefusal(st, origin, InsecureHttp.R_PRESIGNED_ONE_HOP)
            if (decision == InsecureHttp.Hop.FOLLOW_DROP_CREDENTIALS && (request.strict || !request.presignedRead)) {
                throw InsecureHttp.redirectRefusal(st, origin, InsecureHttp.R_CROSS_ORIGIN)
            }
            if (hops >= InsecureHttp.MAX_REDIRECTS) throw InsecureHttp.redirectRefusal(st, origin, InsecureHttp.R_TOO_MANY)
            if (!seen.add(next.toString())) throw InsecureHttp.redirectRefusal(st, origin, InsecureHttp.R_LOOP)
            hops++

            // 303, and a 301 or 302 after a POST, become a GET with no body (HEAD stays HEAD).
            var method = cur.method
            val toGet = if (st == 303) method != "HEAD" else (st == 301 || st == 302) && method == "POST"
            if (toGet) method = "GET"
            var hdrs = cur.headers
            var body = cur.body
            var parts = cur.parts
            var bytes = cur.bytes
            if (toGet) {
                body = null; parts = null; bytes = null
                hdrs = hdrs.filterKeys { !it.equals("content-type", true) && !it.equals("content-length", true) }
            }
            if (decision == InsecureHttp.Hop.FOLLOW_DROP_CREDENTIALS) {
                // The presigned read's one hop: a GET with no body and only the allow-listed headers.
                val hasBody = (body != null && body.isNotEmpty()) || parts != null || (bytes != null && bytes.isNotEmpty())
                if (hasBody) throw InsecureHttp.redirectRefusal(st, origin, InsecureHttp.R_BODY_CROSS_ORIGIN)
                if (method != "GET") throw InsecureHttp.redirectRefusal(st, origin, InsecureHttp.R_PRESIGNED_ONE_HOP)
                hdrs = hdrs.filterKeys { !InsecureHttp.isCredentialHeader(it) }
                leftOrigin = true
            }
            cur = copy(cur, next.toString(), method, hdrs, body, parts, bytes)
        }
    }

    /** [r] with the given fields, sent once: the transport must hand a 3xx back unfollowed. */
    private fun copy(
        r: HttpRequest, url: String, method: String, headers: Map<String, String>, body: String?, parts: List<FormPart>?, bytes: ByteArray?,
    ) = HttpRequest(method, url, headers, body, parts, strict = r.strict, bytes = bytes, followRedirects = false, presignedRead = r.presignedRead)
}
