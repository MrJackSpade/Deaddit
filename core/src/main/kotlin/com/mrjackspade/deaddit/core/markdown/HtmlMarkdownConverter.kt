package com.mrjackspade.deaddit.core.markdown

/** Converts Reddit body_html to markdown text suitable for editing. */
object HtmlMarkdownConverter {
    fun convert(html: String?): String = convert(html, forEdit = false, emptySet())

    /**
     * The markdown for the edit box: images as `![image](key)`, which MarkdownRichTextConverter sends
     * back as the same image. [media] is the keys of the comment's media_metadata, which tell its
     * images from links in Reddit's body_html, where both are links (www has images as figures).
     */
    fun convertForEdit(html: String?, media: Set<String> = emptySet()): String = convert(html, forEdit = true, media)

    private fun convert(html: String?, forEdit: Boolean, media: Set<String>): String {
        if (html.isNullOrEmpty()) {
            return ""
        }

        val document = HapHtml.parse(html)

        // Reddit wraps body_html in <div class="md">...</div>
        val root = document.descendantElements().firstOrNull { e ->
            e.name == "div" && e.attributes.any { it.name == "class" && it.value == "md" }
        } ?: document

        return Conversion(HtmlWhitespace(root), forEdit, media).convert(root)
    }
}

/** One document's conversion; [whitespace] has its text, and [forEdit] writes images as their media keys. */
private class Conversion(private val whitespace: HtmlWhitespace, private val forEdit: Boolean, private val media: Set<String>) {
    fun convert(root: HapElement): String {
        val sb = StringBuilder()
        processChildren(root, sb)

        // Trim trailing newlines
        trimTrailingNewlines(sb)

        return sb.toString()
    }

    private fun trimTrailingNewlines(sb: StringBuilder) {
        while (sb.isNotEmpty() && sb[sb.length - 1] == '\n') {
            sb.setLength(sb.length - 1)
        }
    }

    private fun endsWithNewline(sb: StringBuilder) = sb[sb.length - 1] == '\n'

    private fun processChildren(parent: HapElement, sb: StringBuilder) {
        for (child in parent.children) {
            processNode(child, sb)
        }
    }

    private fun quoteDepth(line: String): Int {
        var depth = 0
        var i = 0

        while (i + 1 < line.length && line[i] == '>' && line[i + 1] == ' ') {
            depth++
            i += 2
        }

        // Also count a trailing ">" with no space (e.g. the empty-quote line ">")
        if (i < line.length && line[i] == '>' && i + 1 == line.length) {
            depth++
        }

        return depth
    }

    private fun isEmptyQuoteLine(line: String): Boolean {
        // True for "> ", "> > ", "> > >", etc. — lines that are only `>` markers and whitespace.
        for (c in line) {
            if (c != '>' && c != ' ') {
                return false
            }
        }

        return true
    }

    private fun processNode(node: HapNode, sb: StringBuilder) {
        when (node) {
            is HapText -> sb.append(whitespace.text(node))
            is HapElement -> processElement(node, sb)
            is HapComment -> {}
        }
    }

    private fun processElement(node: HapElement, sb: StringBuilder) {
        when (node.name) {
            "p" -> {
                if (sb.isNotEmpty() && !endsWithNewline(sb)) {
                    sb.append("\n\n")
                }

                processChildren(node, sb)
                sb.append("\n\n")
            }

            "br" -> sb.append('\n')

            "strong", "b" -> {
                sb.append("**")
                processChildren(node, sb)
                sb.append("**")
            }

            "em", "i" -> {
                // An image Reddit was still processing when the comment was rendered
                val processing = if (forEdit) PROCESSING_IMAGE.matchEntire(getInnerText(node)) else null

                if (processing != null) {
                    sb.append(image(processing.groupValues[1]))
                } else {
                    sb.append('*')
                    processChildren(node, sb)
                    sb.append('*')
                }
            }

            "figure" -> if (forEdit) processFigure(node, sb) else processChildren(node, sb)

            "del", "s" -> {
                sb.append("~~")
                processChildren(node, sb)
                sb.append("~~")
            }

            "sup" -> {
                sb.append("^(")
                processChildren(node, sb)
                sb.append(')')
            }

            "a" -> {
                val href = node.attribute("href")
                val linkText = getInnerText(node)
                val ownImage = href?.let { imageKey(DotNetText.htmlDecode(it)!!) }?.takeIf { it in media }

                if (ownImage != null) {
                    sb.append(image(ownImage))
                } else if (href != null) {
                    // Bare URL (link text matches href)
                    if (linkText == href || linkText == DotNetText.htmlDecode(href)) {
                        sb.append(linkText)
                    } else {
                        sb.append('[')
                        sb.append(linkText)
                        sb.append("](")
                        sb.append(href)
                        sb.append(')')
                    }
                } else {
                    sb.append(linkText)
                }
            }

            "code" -> {
                // Check if inside a <pre> (block code) — handled by pre case
                if (node.parent?.name == "pre") {
                    sb.append(DotNetText.htmlDecode(node.innerText()))
                } else {
                    sb.append('`')
                    sb.append(DotNetText.htmlDecode(node.innerText()))
                    sb.append('`')
                }
            }

            "pre" -> {
                if (sb.isNotEmpty() && !endsWithNewline(sb)) {
                    sb.append("\n\n")
                }

                sb.append("```\n")
                processChildren(node, sb)
                sb.append("\n```\n\n")
            }

            "blockquote" -> {
                if (sb.isNotEmpty() && !endsWithNewline(sb)) {
                    sb.append("\n\n")
                }

                val inner = StringBuilder()
                processChildren(node, inner)

                // Trim trailing newlines from inner content
                trimTrailingNewlines(inner)

                val prefixed = inner.toString().split('\n').map { "> $it" }.toMutableList()

                // Reddit's parser drops deeper-nested content when quote depth drops by
                // more than one level across a paragraph break. The empty-quote separator
                // (e.g. "> " after stripping one level) becomes a blank line that splits
                // the next paragraph out of the nested blockquote entirely. Bump the
                // separator AND the next content line up to depth (deepDepth - 1) so the
                // parser stays inside the inner blockquote when re-parsing.
                var i = 0
                while (i + 2 < prefixed.size) {
                    val deepDepth = quoteDepth(prefixed[i])
                    val sepDepth = quoteDepth(prefixed[i + 1])
                    val nextDepth = quoteDepth(prefixed[i + 2])

                    if (isEmptyQuoteLine(prefixed[i + 1]) && deepDepth - nextDepth >= 2) {
                        val bumpedDepth = deepDepth - 1
                        // Enumerable.Repeat throws on a negative count.
                        val count = bumpedDepth - sepDepth
                        require(count >= 0) { "count ('$count') must be a non-negative value." }
                        val bumpPrefix = "> ".repeat(count)
                        prefixed[i + 1] = bumpPrefix + prefixed[i + 1]
                        prefixed[i + 2] = bumpPrefix + prefixed[i + 2]
                    }

                    i++
                }

                for (line in prefixed) {
                    sb.append(line)
                    sb.append('\n')
                }

                sb.append('\n')
            }

            "table" -> {
                if (sb.isNotEmpty() && !endsWithNewline(sb)) {
                    sb.append("\n\n")
                }

                processTable(node, sb)
                sb.append('\n')
            }

            // Handled by processTable
            "thead", "tbody", "tr", "th", "td" -> {}

            "span" -> {
                // Spoiler spans: <span class="md-spoiler-text">
                val cls = node.attribute("class")

                if (cls != null && cls.contains("spoiler")) {
                    sb.append(">!")
                    processChildren(node, sb)
                    sb.append("!<")
                } else {
                    processChildren(node, sb)
                }
            }

            // www's spoilers
            "shreddit-spoiler" -> {
                sb.append(">!")
                processChildren(node, sb)
                sb.append("!<")
            }

            "div" -> processChildren(node, sb)

            "hr" -> {
                if (sb.isNotEmpty() && !endsWithNewline(sb)) {
                    sb.append("\n\n")
                }

                sb.append("---\n\n")
            }

            "ul", "ol" -> {
                if (sb.isNotEmpty() && !endsWithNewline(sb)) {
                    sb.append("\n\n")
                }

                processList(node, sb)
                sb.append('\n')
            }

            // Handled by processList
            "li" -> {}

            "h1", "h2", "h3", "h4", "h5", "h6" -> {
                if (sb.isNotEmpty() && !endsWithNewline(sb)) {
                    sb.append("\n\n")
                }

                val level = node.name[1] - '0'
                sb.append("#".repeat(level))
                sb.append(' ')
                processChildren(node, sb)
                sb.append("\n\n")
            }

            else -> processChildren(node, sb)
        }
    }

    /**
     * www's image: a link to the full image, whose file name ends in its media key. A GIF from Giphy
     * is there without its ID, so it stays the link it is.
     */
    private fun processFigure(node: HapElement, sb: StringBuilder) {
        val href = node.descendantElements().firstOrNull { it.name == "a" && it.attribute("href") != null }?.attribute("href")
            ?: throw IllegalArgumentException("A <figure> without a link")
        val url = DotNetText.htmlDecode(href)!!

        if (sb.isNotEmpty() && !endsWithNewline(sb)) {
            sb.append("\n\n")
        }

        sb.append(imageKey(url)?.let(::image) ?: url)
        sb.append("\n\n")
    }

    private fun image(key: String) = "![image]($key)"

    private fun imageKey(url: String): String? = REDDIT_IMAGE.find(url)?.groupValues?.get(1)

    private fun processTable(tableNode: HapElement, sb: StringBuilder) {
        val rows = mutableListOf<List<String>>()

        for (section in tableNode.children) {
            if (section !is HapElement) {
                continue
            }

            for (tr in section.children) {
                if (tr !is HapElement || tr.name != "tr") {
                    continue
                }

                val cells = tr.children
                    .filter { it is HapElement && (it.name == "th" || it.name == "td") }
                    .map { DotNetText.trim(getInnerText(it as HapElement)) }

                rows.add(cells)
            }

            // Add separator after thead
            if (section.name == "thead" && rows.isNotEmpty()) {
                val colCount = rows[rows.size - 1].size
                rows.add(List(colCount) { "---" })
            }
        }

        for (row in rows) {
            sb.append("| ")
            sb.append(row.joinToString(" | "))
            sb.append(" |\n")
        }
    }

    private fun processList(listNode: HapElement, sb: StringBuilder) {
        val ordered = listNode.name == "ol"
        var index = 1

        for (li in listNode.children) {
            if (li !is HapElement || li.name != "li") {
                continue
            }

            if (ordered) {
                sb.append("$index. ")
                index++
            } else {
                sb.append("- ")
            }

            val liContent = StringBuilder()
            processChildren(li, liContent)

            // Trim trailing newlines from li content
            trimTrailingNewlines(liContent)

            sb.append(liContent)
            sb.append('\n')
        }
    }

    private fun getInnerText(node: HapElement): String {
        val sb = StringBuilder()
        processChildren(node, sb)
        return sb.toString()
    }

    private companion object {
        /** `https://preview.redd.it/<title>-v0-<key>.jpeg?...`, or the key alone. */
        val REDDIT_IMAGE = Regex("""^https://(?:preview|i)\.redd\.it/(?:[^/?]*-)?([A-Za-z0-9]+)\.\w+(?:\?|$)""")

        val PROCESSING_IMAGE = Regex("""Processing img ([A-Za-z0-9]+)\.\.\.""")
    }
}
