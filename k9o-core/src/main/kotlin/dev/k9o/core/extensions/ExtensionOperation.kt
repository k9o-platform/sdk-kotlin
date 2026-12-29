package dev.k9o.core.extensions

/**
 * One route of an extension, as the generated tables describe it: [method] an HTTP verb, [path] relative to the
 * extension's mount with `{name}` placeholders, [pathParams] the placeholder names, [body] "json", "bytes" or null.
 */
class ExtensionOperation(val method: String, val path: String, pathParams: List<String>, val body: String?) {
    val pathParams: List<String> = pathParams.toList()
}
