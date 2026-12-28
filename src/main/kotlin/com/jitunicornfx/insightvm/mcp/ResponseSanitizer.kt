package com.jitunicornfx.insightvm.mcp

import com.jitunicornfx.insightvm.mcp.Rapid7Client.ApiResponse
import com.jitunicornfx.insightvm.mcp.catalog.ApiFamily
import com.jitunicornfx.insightvm.mcp.catalog.CatalogOp
import com.jitunicornfx.insightvm.mcp.catalog.CatalogTools
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64

/**
 * Converts raw API responses into model-safe tool results.
 *
 *  - JSON is pretty-printed.
 *  - HTML (policy rationale/remediation/proof endpoints) is reduced to plain text: `<script>` and
 *    `<style>` blocks are removed with their content, tags are stripped, entities are decoded, and
 *    the result is re-escaped so no markup can reach a client that renders tool output.
 *  - Plain text has control characters scrubbed.
 *  - Binary payloads (zip log bundles, report files) are never dumped into the conversation: a small
 *    JSON descriptor (size, sha256, content type) plus a capped base64 prefix is returned instead.
 *
 * Everything that originated from the API is then wrapped in the untrusted-data fence.
 */
object ResponseSanitizer {

    /**
     * How much of a binary payload is inlined as base64. Base64 costs 4 characters per 3 bytes and
     * the model can do nothing with an opaque blob, so this is sized to identify a payload (magic
     * bytes, a header) rather than to carry one — 256 KiB of base64 was 349,528 characters, well
     * past the whole response budget on its own.
     */
    const val MAX_INLINE_BINARY_BYTES = 4_096

    // Openers and closers only. Where the markup ends is found by [replaceMarkup].
    private val RAW_TEXT_OPEN = Regex("(?i)<(script|style)\\b")
    private val SCRIPT_CLOSE = Regex("(?i)</script\\s*>")
    private val STYLE_CLOSE = Regex("(?i)</style\\s*>")
    private val BLOCK_OPEN = Regex("(?i)<\\s*(/?(p|div|br|li|tr|h[1-6]|ul|ol|table|section|article|pre|blockquote)|hr)\\b")
    private val ENTITY = Regex("&(#x[0-9a-fA-F]{1,6}|#[0-9]{1,7}|[a-zA-Z][a-zA-Z0-9]{1,31});")
    private val CONTROL = Regex("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F\\x7F-\\x9F]")
    private val MULTI_BLANK = Regex("\\n{3,}")
    private val TRAILING_WS = Regex("[ \\t]+\\n")
    private val INLINE_WS_RUN = Regex("[ \\t]{2,}")

    private val NAMED_ENTITIES = mapOf(
        "amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ",
        "copy" to "©", "reg" to "®", "trade" to "™", "mdash" to "—", "ndash" to "–", "hellip" to "…",
        "laquo" to "«", "raquo" to "»", "ldquo" to "“", "rdquo" to "”", "lsquo" to "‘", "rsquo" to "’",
    )

    /**
     * Reduce HTML to escaped plain text. The output contains no `<`, `>` or raw `&`.
     *
     * The time taken grows with the length of [html] and no faster. This runs after the HTTP exchange,
     * so no timeout covers it, and a scanned host can influence what a proof contains. An opener that
     * is never closed is not markup: it stays as text and is escaped.
     */
    fun htmlToText(html: String): String {
        var s = html.replace("\r\n", "\n")
        s = stripScriptsAndStyles(s)
        s = replaceMarkup(s, " ", { from -> s.indexOf("<!--", from).asSpan(4) }) { it.end.endOf(s, "-->") }
        s = replaceMarkup(s, "\n", { from -> BLOCK_OPEN.find(s, from).asSpan() }) { it.end.endOf(s, ">") }
        s = replaceMarkup(s, " ", { from -> s.indexOf('<', from).asSpan(1) }) { it.end.endOf(s, ">") }
        s = decodeEntities(s)
        s = scrubControlCharacters(s)
        s = s.lines().joinToString("\n") { INLINE_WS_RUN.replace(it.trim(), " ") }
        s = MULTI_BLANK.replace(s, "\n\n").trim()
        return escapeMarkup(s)
    }

    /** Remove `<script>` and `<style>` elements with their content. */
    private fun stripScriptsAndStyles(text: String): String {
        var scriptCloses = true
        var styleCloses = true
        return replaceMarkup(text, " ", { from -> RAW_TEXT_OPEN.find(text, from).asSpan() }) { open ->
            val script = text.startsWith("script", open.start + 1, ignoreCase = true)
            // Once one element has no closing tag, no later one of that name has either. The other
            // name may still close, so this opener is skipped rather than ending the scan.
            if (!(if (script) scriptCloses else styleCloses)) return@replaceMarkup SKIP
            val contentStart = open.end.endOf(text, ">")
            if (contentStart == STOP) return@replaceMarkup STOP
            val close = (if (script) SCRIPT_CLOSE else STYLE_CLOSE).find(text, contentStart)
            if (close == null) {
                if (script) scriptCloses = false else styleCloses = false
                SKIP
            } else {
                close.range.last + 1
            }
        }
    }

    /** From [start] to before [end]. */
    private class Span(val start: Int, val end: Int)

    /** This opener is not closed, but a later one may be. */
    private const val SKIP = -1

    /** Neither this opener nor any later one is closed. */
    private const val STOP = -2

    /**
     * Replace every piece of markup in [text] with [replacement], in one pass.
     *
     * [nextOpen] finds the next opener at or after an index. [closeOf] returns the index after the
     * terminator, [SKIP] or [STOP]. A regex with the terminator inside it searches to the end of the
     * text again from every unclosed opener, which took minutes on a megabyte of `<`. Here a failed
     * search ends the scan, because a terminator missing after one opener is missing after them all.
     */
    private inline fun replaceMarkup(
        text: String,
        replacement: String,
        nextOpen: (Int) -> Span?,
        closeOf: (Span) -> Int,
    ): String {
        val out = StringBuilder(text.length)
        var copied = 0
        var from = 0
        while (true) {
            val open = nextOpen(from) ?: break
            val close = closeOf(open)
            if (close == STOP) break
            if (close == SKIP) {
                from = open.end
                continue
            }
            out.append(text, copied, open.start).append(replacement)
            copied = close
            from = close
        }
        return if (copied == 0) text else out.append(text, copied, text.length).toString()
    }

    private fun MatchResult?.asSpan(): Span? = this?.let { Span(it.range.first, it.range.last + 1) }

    private fun Int.asSpan(length: Int): Span? = if (this < 0) null else Span(this, this + length)

    /** The index after the first [terminator] at or after this one, or [STOP]. */
    private fun Int.endOf(text: String, terminator: String): Int =
        text.indexOf(terminator, this).let { if (it < 0) STOP else it + terminator.length }

    /** Decode numeric and common named HTML entities; unknown entities are left as-is. */
    internal fun decodeEntities(text: String): String = ENTITY.replace(text) { m ->
        val body = m.groupValues[1]
        when {
            body.startsWith("#x") || body.startsWith("#X") ->
                body.substring(2).toIntOrNull(16)?.let(::codePointOrNull) ?: m.value
            body.startsWith("#") -> body.substring(1).toIntOrNull()?.let(::codePointOrNull) ?: m.value
            else -> NAMED_ENTITIES[body.lowercase()] ?: m.value
        }
    }

    private fun codePointOrNull(cp: Int): String? =
        if (cp in 0x20..0x10FFFF && cp !in 0xD800..0xDFFF && cp != 0x7F) String(Character.toChars(cp)) else null

    /** Escape the three characters that could re-form markup. */
    internal fun escapeMarkup(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    /**
     * Replace the two characters that can open or close an HTML tag. API data (host names, banners,
     * vulnerability proofs, descriptions) is attacker-influenced and MCP clients frequently render tool
     * output as Markdown/HTML; `&lt;`/`&gt;` keep the text readable and reversible for the model while
     * making `<script>` and friends inert. `&` is left alone so already-escaped data is not double-escaped.
     */
    internal fun neutralizeMarkup(text: String): String = text.replace("<", "&lt;").replace(">", "&gt;")

    /**
     * Remove the C0 and C1 control characters except tab and newline. A carriage return becomes a
     * newline: left alone it lets the rest of a line overwrite its start in a terminal. The C1 range
     * matters because U+009B is ESC and `[` in a single character.
     */
    fun scrubControlCharacters(text: String): String =
        CONTROL.replace(text.replace("\r\n", "\n").replace('\r', '\n'), "")

    /**
     * Format a binary payload as a JSON descriptor with a capped base64 prefix.
     *
     * When the payload is larger than can usefully be inlined and a [spool] store is available, the
     * whole thing is written to a file and its path added to the descriptor — a log bundle or a
     * report is something the operator wants on disk, and base64 in a conversation is the one form
     * in which it is useless to everybody.
     */
    fun describeBinary(
        bytes: ByteArray,
        contentType: String?,
        truncated: Boolean,
        spool: SpoolStore? = null,
        label: String = "binary",
    ): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val inline = bytes.copyOf(minOf(bytes.size, MAX_INLINE_BINARY_BYTES))
        var spilledTo: String? = null
        var spillError: String? = null
        if (spool != null && bytes.size > MAX_INLINE_BINARY_BYTES) {
            runCatching {
                val path = spool.newSpoolFile(label, SpoolStore.BINARY_SUFFIX)
                Files.write(path, bytes)
                path.toString()
            }.onSuccess { spilledTo = it }
                .onFailure { spillError = it.message ?: it::class.simpleName }
        }
        return buildString {
            append("{\n")
            append("  \"contentType\": \"").append(contentType?.let(::escapeJson) ?: "application/octet-stream").append("\",\n")
            append("  \"bytes\": ").append(bytes.size).append(",\n")
            append("  \"sha256\": \"").append(digest).append("\",\n")
            append("  \"responseTruncated\": ").append(truncated).append(",\n")
            spilledTo?.let { append("  \"path\": \"").append(escapeJson(it)).append("\",\n") }
            spillError?.let { append("  \"pathError\": \"").append(escapeJson(it)).append("\",\n") }
            append("  \"base64Truncated\": ").append(inline.size < bytes.size).append(",\n")
            append("  \"base64\": \"").append(Base64.getEncoder().encodeToString(inline)).append("\"\n")
            append("}")
        }
    }

    private fun escapeJson(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")

    /**
     * Convert an API response into a tool result, marking non-2xx responses as errors.
     *
     * Sanitisation runs BEFORE the budget: `neutralizeMarkup` turns `<` into `&lt;`, a 4x expansion
     * on the worst input (InsightVM embeds HTML proofs inside JSON strings), so budgeting first
     * would let a "200,000-character" result reach the model as 800,000. Neutralisation is
     * JSON-validity-preserving — `<`/`>` are never structural — so the structural rung still has a
     * real tree to trim.
     */
    fun toToolResult(
        response: ApiResponse,
        op: CatalogOp,
        family: ApiFamily,
        budget: ResultBudget = ResultBudget.active,
        keepRecordLinks: Boolean = false,
        spool: SpoolStore? = null,
    ): CallToolResult {
        val ct = response.contentType?.lowercase().orEmpty()
        // The response's own content type wins; the catalog's documented type is only a fallback
        // for responses that omit it.
        val effectiveType = ct.ifEmpty { op.responses.success }
        // Rapid7Client already chose text or bytes, from the label and the catalog's binary flag, with
        // the one classifier. Bytes are never decoded here: download_report's gzip is labelled JSON.
        val bytes = response.bytes
        val sanitized: String
        val isJson: Boolean
        when {
            bytes != null -> {
                sanitized = describeBinary(bytes, response.contentType, response.truncated, spool, op.name)
                isJson = true
            }
            // htmlToText already scrubs and escapes; a second pass would double-escape.
            effectiveType.startsWith("text/html") -> {
                sanitized = htmlToText(response.text.orEmpty())
                isJson = false
            }
            else -> {
                sanitized = neutralizeMarkup(scrubControlCharacters(response.text.orEmpty()))
                isJson = effectiveType.contains("json")
            }
        }
        val rendered = renderWithinBudget(sanitized, budget, response.ok, isJson, keepRecordLinks, response.truncated)
        val text = buildString {
            if (!response.ok) {
                append("${family.displayName} returned HTTP ${response.status}.")
                val safeToRepeat = op.readOnly || op.method in CatalogTools.IDEMPOTENT_METHODS
                statusHint(response.status, family, safeToRepeat)?.let { append(" $it") }
                append("\n")
            }
            if (rendered.text.isBlank()) {
                append(if (response.ok) "Success (HTTP ${response.status}, empty response body)." else "(empty response body)")
            } else {
                append(wrapUntrusted(rendered.text))
            }
            // Server-authored, outside the fence, and only ever present when something was actually
            // compacted, dropped or cut — the happy path must end at UNTRUSTED_END.
            rendered.notice?.let { append("\n\n").append(it) }
            if (response.truncated && response.bytes == null) {
                append("\n[Response body truncated at ${response.limitBytes} bytes; narrow the query (page size, filters) to see everything.]")
            }
        }
        return CallToolResult(content = listOf(TextContent(text)), isError = !response.ok)
    }
}
