package com.mrjackspade.deaddit.core.markdown

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Converts markdown text to Reddit's richtext JSON document format.
 *
 * The result is the JSON of Reddit.Api's `RichTextDocument`, which the native bridge's `CommentRichText` /
 * `EditRichText` commands deserialize:
 * `{"document":[{"e":"par","c":[{"e":"text","t":"hi","f":[[1,0,2]]}]}, {"e":"img","id":"key"}, ...]}`.
 * Element keys are `e` (type: par, text, img, link, blockquote, code, raw, spoilertext), `id`, `t`, `c` (children),
 * `u` (url) and `f` (format runs `[code, start, length]`); keys whose value is null are omitted.
 */
object MarkdownRichTextConverter {
    private const val PARAGRAPH = "par"
    private const val TEXT = "text"
    private const val IMAGE = "img"
    private const val LINK = "link"
    private const val BLOCKQUOTE = "blockquote"
    private const val CODE = "code"
    private const val RAW = "raw"
    private const val SPOILER = "spoilertext"

    /** Mirror of Reddit.Api's `RichTextElement`; built mutably like the C# and encoded once at the end. */
    private class Element(val type: String) {
        var id: String? = null
        var text: String? = null
        var children: MutableList<Element>? = null
        var url: String? = null
        var format: List<List<Int>>? = null

        fun toJson(): JsonObject = buildJsonObject {
            put("e", type)
            id?.let { put("id", it) }
            text?.let { put("t", it) }
            children?.let { c -> put("c", JsonArray(c.map { it.toJson() })) }
            url?.let { put("u", it) }
            format?.let { f -> put("f", JsonArray(f.map { run -> JsonArray(run.map(::JsonPrimitive)) })) }
        }
    }

    private class FormatRun(val format: Int, val start: Int, val length: Int)

    private fun textElement(value: String) = Element(TEXT).apply { text = value }

    private fun withChildren(type: String, children: MutableList<Element>) = Element(type).apply { this.children = children }

    /**
     * The document for an edit. Reddit's edit endpoint turns richtext back into markdown without escaping
     * parentheses in URLs, which would cut the link short, so they're escaped here.
     */
    fun convertForEdit(markdown: String?): JsonObject = toJson(elements(markdown).onEach(::escapeUrls))

    private fun escapeUrls(element: Element) {
        element.url = element.url?.replace("(", "\\(")?.replace(")", "\\)")
        element.children?.forEach(::escapeUrls)
    }

    fun convert(markdown: String?): JsonObject = toJson(elements(markdown))

    private fun elements(markdown: String?): List<Element> {
        val document = mutableListOf<Element>()

        if (markdown.isNullOrEmpty()) {
            document.add(withChildren(PARAGRAPH, mutableListOf(textElement(""))))
            return document
        }

        // First extract fenced code blocks, which span across paragraph boundaries
        for ((content, isCode) in extractCodeBlocks(markdown)) {
            if (isCode) {
                document.add(withChildren(CODE, mutableListOf(Element(RAW).apply { text = content })))
            } else {
                // Split non-code content into paragraphs on double newline
                for (paragraph in content.split("\n\n")) {
                    addParagraphElements(document, paragraph)
                }
            }
        }

        return document
    }

    private fun toJson(document: List<Element>): JsonObject =
        buildJsonObject { put("document", JsonArray(document.map { it.toJson() })) }

    /**
     * Splits markdown into alternating (text, false) and (code, true) segments
     * by extracting fenced code blocks (```...```).
     */
    private fun extractCodeBlocks(markdown: String): List<Pair<String, Boolean>> {
        val blocks = mutableListOf<Pair<String, Boolean>>()
        var i = 0

        while (i < markdown.length) {
            // Look for opening ```
            val fenceStart = markdown.indexOf("```", i)

            if (fenceStart == -1) {
                // No more code blocks, rest is text
                val remaining = markdown.substring(i)

                if (remaining.isNotEmpty()) {
                    blocks.add(remaining to false)
                }

                break
            }

            // Add text before the fence
            if (fenceStart > i) {
                var before = markdown.substring(i, fenceStart)

                // Trim trailing \n\n that precedes the fence
                if (before.endsWith("\n\n")) {
                    before = before.substring(0, before.length - 2)
                }

                if (before.isNotEmpty()) {
                    blocks.add(before to false)
                }
            }

            // Skip past opening ``` and optional language identifier
            val lineEnd = markdown.indexOf('\n', fenceStart)

            if (lineEnd == -1) {
                // Unclosed fence at end of string, treat as text
                blocks.add(markdown.substring(fenceStart) to false)
                break
            }

            val codeStart = lineEnd + 1

            // Find closing ```
            val fenceEnd = markdown.indexOf("\n```", codeStart)

            if (fenceEnd == -1) {
                // Unclosed fence, treat rest as code
                blocks.add(markdown.substring(codeStart) to true)
                break
            }

            blocks.add(markdown.substring(codeStart, fenceEnd) to true)

            // Move past closing ``` and optional trailing newlines
            i = fenceEnd + 4 // "\n```" is 4 chars

            // Skip trailing \n\n after the closing fence
            if (i < markdown.length && markdown[i] == '\n') {
                i++
            }

            if (i < markdown.length && markdown[i] == '\n') {
                i++
            }
        }

        return blocks
    }

    /** Checks if the paragraph is a blockquote (lines starting with >) and handles accordingly. */
    private fun addParagraphElements(document: MutableList<Element>, rawParagraph: String) {
        val trimmed = DotNetText.trimStart(rawParagraph)

        if (trimmed.startsWith('>') && !trimmed.startsWith(">!")) {
            // Strip > prefix from each line to get inner content
            val inner = rawParagraph.split('\n').joinToString("\n") { l ->
                val lt = DotNetText.trimStart(l)

                when {
                    lt.startsWith("> ") -> lt.substring(2)
                    lt.startsWith('>') -> lt.substring(1)
                    else -> l
                }
            }

            val blockquoteChildren = mutableListOf<Element>()

            // Inner content may contain multiple paragraphs separated by \n\n
            for (innerParagraph in inner.split("\n\n")) {
                addParagraphElements(blockquoteChildren, innerParagraph)
            }

            document.add(withChildren(BLOCKQUOTE, blockquoteChildren))
        } else {
            addParagraphContent(document, rawParagraph)
        }
    }

    /**
     * Splits a paragraph around ![image](key) placeholders, adding
     * text paragraphs and image elements directly to the document.
     */
    private fun addParagraphContent(document: MutableList<Element>, paragraph: String) {
        var lastIndex = 0
        var i = 0

        while (i < paragraph.length) {
            // Look for ![image](
            if (paragraph[i] == '!' && i + 9 < paragraph.length && paragraph.regionMatches(i, "![image](", 0, 9)) {
                val closeP = paragraph.indexOf(')', i + 9)

                if (closeP != -1) {
                    // Flush text before the image
                    if (i > lastIndex) {
                        document.add(withChildren(PARAGRAPH, parseInline(paragraph.substring(lastIndex, i))))
                    }

                    document.add(Element(IMAGE).apply { id = paragraph.substring(i + 9, closeP) })

                    i = closeP + 1
                    lastIndex = i
                    continue
                }
            }

            i++
        }

        // Flush remaining text
        if (lastIndex < paragraph.length) {
            document.add(withChildren(PARAGRAPH, parseInline(paragraph.substring(lastIndex))))
        } else if (lastIndex == 0 && paragraph.isEmpty()) {
            document.add(withChildren(PARAGRAPH, mutableListOf(textElement(""))))
        }
    }

    private fun parseInline(text: String): MutableList<Element> {
        val elements = mutableListOf<Element>()

        if (text.isEmpty()) {
            elements.add(textElement(""))
            return elements
        }

        addTextRuns(elements, text)

        if (elements.isEmpty()) {
            elements.add(textElement(""))
        }

        return elements
    }

    /**
     * Parses markdown inline formatting (bold, italic, strikethrough, code, links)
     * into richtext text elements with format arrays.
     */
    private fun addTextRuns(elements: MutableList<Element>, text: String) {
        // Reddit richtext format codes:
        // 1 = bold
        // 2 = italic
        // 8 = strikethrough
        // 32 = superscript
        // 64 = inline code

        val formats = mutableListOf<FormatRun>()
        val plainText = extractFormats(text, formats, elements)

        if (plainText.isEmpty() && elements.isNotEmpty()) {
            return
        }

        val element = textElement(plainText)

        if (formats.isNotEmpty()) {
            element.format = formats.map { listOf(it.format, it.start, it.length) }
        }

        elements.add(element)
    }

    /**
     * Extracts formatting markers from markdown text, returning the plain text
     * and populating the formats list with (formatCode, startIndex, length) tuples.
     * Links and spoilers are added directly to elements as separate richtext elements.
     */
    private fun extractFormats(markdown: String, formats: MutableList<FormatRun>, elements: MutableList<Element>): String {
        val result = StringBuilder(markdown.length)
        var i = 0

        fun appendRun(inner: String, format: Int) {
            val start = result.length
            result.append(inner)
            formats.add(FormatRun(format, start, inner.length))
        }

        // Ends the text so far, for an element of its own to follow it
        fun flushText() {
            if (result.isEmpty()) return
            elements.add(textElement(result.toString()).apply { if (formats.isNotEmpty()) format = formats.map { listOf(it.format, it.start, it.length) } })
            formats.clear()
            result.setLength(0)
        }

        // Text inside a marker: its links are links in the marker's formatting. The spaces beside a link
        // aren't formatted: an edit goes through markdown, where "**bold **" isn't bold
        fun appendLinked(inner: String, vararg codes: Int) {
            val parts = linked(inner, codes)

            for (part in parts) {
                if (part.type == TEXT) {
                    val text = part.text!!
                    val formatted = if (parts.size > 1) text.trim() else text
                    val start = result.length + if (parts.size > 1) text.length - text.trimStart().length else 0
                    result.append(text)
                    if (formatted.isNotEmpty()) codes.forEach { formats.add(FormatRun(it, start, formatted.length)) }
                } else {
                    flushText()
                    elements.add(part)
                }
            }
        }

        while (i < markdown.length) {
            // Links come first, so the markers a URL can contain (_ * ~ ^ `) aren't read as formatting
            val link = linkAt(markdown, i)

            if (link != null) {
                flushText()
                elements.add(link.element)
                i = link.end
                continue
            }

            // Spoiler: >!text!<
            if (markdown[i] == '>' && i + 1 < markdown.length && markdown[i + 1] == '!') {
                val end = markdown.indexOf("!<", i + 2)

                if (end != -1) {
                    flushText()
                    elements.add(withChildren(SPOILER, linked(markdown.substring(i + 2, end))))
                    i = end + 2
                    continue
                }
            }

            // Inline code: `code`
            if (markdown[i] == '`') {
                val end = markdown.indexOf('`', i + 1)

                if (end != -1) {
                    appendRun(markdown.substring(i + 1, end), 64)
                    i = end + 1
                    continue
                }
            }

            // Underscores inside a word (snake_case, u/some_name) are text, as in Reddit's markdown
            if (markdown[i] == '_' && i > 0 && markdown[i - 1].isLetterOrDigit()) {
                while (i < markdown.length && markdown[i] == '_') result.append(markdown[i++])
                continue
            }

            // Bold+Italic: ***text*** or ___text___
            if (i + 2 < markdown.length &&
                ((markdown[i] == '*' && markdown[i + 1] == '*' && markdown[i + 2] == '*') ||
                    (markdown[i] == '_' && markdown[i + 1] == '_' && markdown[i + 2] == '_'))
            ) {
                val end = closingMarker(markdown, i, 3)

                if (end != -1) {
                    appendLinked(markdown.substring(i + 3, end), 1, 2)
                    i = end + 3
                    continue
                }
            }

            // Bold: **text** or __text__
            if (i + 1 < markdown.length &&
                ((markdown[i] == '*' && markdown[i + 1] == '*') ||
                    (markdown[i] == '_' && markdown[i + 1] == '_'))
            ) {
                val end = closingMarker(markdown, i, 2)

                if (end != -1) {
                    appendLinked(markdown.substring(i + 2, end), 1)
                    i = end + 2
                    continue
                }
            }

            // Italic: *text* or _text_
            if (markdown[i] == '*' || markdown[i] == '_') {
                val end = closingMarker(markdown, i, 1)

                if (end != -1 && end > i + 1) {
                    appendLinked(markdown.substring(i + 1, end), 2)
                    i = end + 1
                    continue
                }
            }

            // Strikethrough: ~~text~~
            if (i + 1 < markdown.length && markdown[i] == '~' && markdown[i + 1] == '~') {
                val end = markdown.indexOf("~~", i + 2)

                if (end != -1) {
                    appendLinked(markdown.substring(i + 2, end), 8)
                    i = end + 2
                    continue
                }
            }

            // Superscript: ^(text) or ^word. Stacked carets (^^^word) are still one level
            if (markdown[i] == '^') {
                val superscript = superscriptAt(markdown, i)

                if (superscript != null) {
                    appendLinked(superscript.first, 32)
                    i = superscript.second
                    continue
                }
            }

            // Plain character
            result.append(markdown[i])
            i++
        }

        return result.toString()
    }

    private val urlPrefixes = listOf("https://", "http://", "ftp://", "www.")

    /** The superscript opening at [open], as its text and where it ends; null when the caret is just a caret. */
    private fun superscriptAt(markdown: String, open: Int): Pair<String, Int>? {
        var start = open
        while (start < markdown.length && markdown[start] == '^') start++

        // Carets with nothing after them: as Reddit does, the last is the superscript of the others
        if (start == markdown.length || DotNetText.isWhiteSpace(markdown[start])) {
            return if (start - open > 1) "^" to start else null
        }

        if (markdown[start] != '(') {
            var end = start
            while (end < markdown.length && !DotNetText.isWhiteSpace(markdown[end])) end++
            return withoutCarets(markdown.substring(start, end)) to end
        }

        // Stacked carets don't open a parenthesis: ^^(two words) raises only "^(two", as on Reddit
        if (start - open > 1) {
            var end = start
            while (end < markdown.length && !DotNetText.isWhiteSpace(markdown[end])) end++
            return markdown.substring(start - 1, end) to end
        }

        // Only a superscript's own parenthesis nests: ^(a (b) c) ends after b, as on Reddit
        var depth = 1
        var i = start + 1

        while (i < markdown.length) {
            if (markdown.startsWith("^(", i)) {
                depth++
                i++
            } else if (markdown[i] == ')' && --depth == 0) {
                return withoutCarets(markdown.substring(start + 1, i)) to i + 1
            }
            i++
        }

        return null
    }

    private val nestedSuperscript = Regex("""\^+\(([^()]*)\)""")
    private val nestedCaret = Regex("""\^+(?=[^\s^])""")

    /** Superscript text without the carets (and their parentheses) of superscripts inside it. */
    private fun withoutCarets(text: String): String {
        var result = text
        while (nestedSuperscript.containsMatchIn(result)) result = nestedSuperscript.replace(result) { it.groupValues[1] }
        return nestedCaret.replace(result, "")
    }

    private class Link(val element: Element, val end: Int)

    /** [text] split into text and links, the links in the formatting of [codes]. */
    private fun linked(text: String, codes: IntArray = intArrayOf()): MutableList<Element> {
        val parts = mutableListOf<Element>()
        var from = 0
        var i = 0

        while (i < text.length) {
            val link = linkAt(text, i)

            if (link == null) {
                i++
                continue
            }

            if (i > from) parts.add(textElement(text.substring(from, i)))
            if (codes.isNotEmpty()) link.element.format = codes.map { listOf(it, 0, link.element.text!!.length) }
            parts.add(link.element)
            i = link.end
            from = i
        }

        if (from < text.length) parts.add(textElement(text.substring(from)))
        return parts
    }

    /** The link starting at [start]: `[text](url)`, a bare URL or `<url>`. Richtext has no links but link elements. */
    private fun linkAt(markdown: String, start: Int): Link? {
        fun link(text: String, url: String, end: Int) = Link(Element(LINK).apply { this.text = text; this.url = url }, end)

        fun bareLink(from: Int, to: Int, end: Int): Link {
            val url = unescape(markdown.substring(from, to))
            return link(url, if (url.startsWith("www.", ignoreCase = true)) "http://$url" else url, end)
        }

        when (markdown[start]) {
            '[' -> {
                val closeBracket = markdown.indexOf("](", start + 1)
                if (closeBracket == -1) return null
                val closeParen = closingParenthesis(markdown, closeBracket + 2)
                if (closeParen == -1) return null
                return link(markdown.substring(start + 1, closeBracket), unescape(markdown.substring(closeBracket + 2, closeParen)), closeParen + 1)
            }

            '<' -> {
                val end = bareUrlEnd(markdown, start + 1)
                return if (end != -1 && end < markdown.length && markdown[end] == '>') bareLink(start + 1, end, end + 1) else null
            }

            else -> {
                val end = bareUrlEnd(markdown, start)
                return if (end != -1) bareLink(start, end, end) else null
            }
        }
    }

    /** Where the parenthesis opened just before [start] closes, past the pairs inside it (Mercury_(planet)), or -1. */
    private fun closingParenthesis(markdown: String, start: Int): Int {
        var depth = 1
        var i = start

        while (i < markdown.length) {
            when (markdown[i]) {
                '\\' -> i++
                '(' -> depth++
                ')' -> if (--depth == 0) return i
            }
            i++
        }

        return -1
    }

    private val escaped = Regex("""\\([!-/:-@\[-`{-~])""")

    /** Markdown's backslash escapes (Foo\_bar) as the characters they stand for. */
    private fun unescape(text: String) = escaped.replace(text) { it.groupValues[1] }

    /**
     * Where the bare URL starting at [start] ends, or -1 when none starts there. As in Reddit's
     * markdown, a URL only starts at a word boundary, and ends before whitespace or an angle bracket,
     * leaving out punctuation after it and a parenthesis it doesn't open.
     */
    private fun bareUrlEnd(markdown: String, start: Int): Int {
        if (start > 0 && markdown[start - 1].isLetterOrDigit()) return -1
        val prefix = urlPrefixes.firstOrNull { markdown.regionMatches(start, it, 0, it.length, ignoreCase = true) } ?: return -1

        var end = start + prefix.length
        while (end < markdown.length && !DotNetText.isWhiteSpace(markdown[end]) && markdown[end] != '<' && markdown[end] != '>') end++

        while (end > start + prefix.length) {
            val last = markdown[end - 1]
            val url = markdown.substring(start, end)
            if (last in "?!.,:*_~'\"" || last == ')' && url.count { it == ')' } > url.count { it == '(' }) end-- else break
        }

        return if (end > start + prefix.length) end else -1
    }

    /**
     * Where the [count] markers opening at [open] close, or -1 when they don't. Underscores, as in
     * Reddit's markdown, don't close inside a word (_foo_bar_ is one run).
     */
    private fun closingMarker(markdown: String, open: Int, count: Int): Int {
        val marker = markdown[open]
        val closing = marker.toString().repeat(count)
        if (marker != '_') return markdown.indexOf(closing, open + count)

        var end = markdown.indexOf(closing, open + count)
        while (end != -1) {
            val after = end + count
            if (after >= markdown.length || !markdown[after].isLetterOrDigit()) return end
            end = markdown.indexOf(closing, end + 1)
        }
        return -1
    }
}
