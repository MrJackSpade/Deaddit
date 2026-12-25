package com.mrjackspade.deaddit.core.markdown

import java.util.IdentityHashMap

/**
 * The text of a document's text nodes as a browser shows it: a run of source whitespace is one space,
 * and none is left at the start or end of a block or next to a line break. www indents its markup
 * (`<p>\n      Hello\n    </p>`), which isn't part of what was written.
 *
 * Non-breaking spaces are text, and code keeps its whitespace.
 */
internal class HtmlWhitespace(root: HapElement) {
    private val texts = IdentityHashMap<HapText, String>()

    /** The text node whose trailing space goes if the line ends here. */
    private var spaceEnded: HapText? = null
    private var atLineStart = true

    init {
        visit(root)
        endLine()
    }

    fun text(node: HapText): String = texts.getValue(node)

    private fun visit(element: HapElement) {
        val breaksLine = element.name in BLOCKS || element.name == "br"
        if (breaksLine) endLine()

        if (element.name == "code" || element.name == "pre") {
            keep(element)
            spaceEnded = null
            atLineStart = false
        } else {
            for (child in element.children) {
                when (child) {
                    is HapText -> collapse(child)
                    is HapElement -> visit(child)
                    is HapComment -> {}
                }
            }
        }

        if (breaksLine) endLine()
    }

    private fun collapse(node: HapText) {
        var text = DotNetText.htmlDecode(node.raw)!!.replace(WHITESPACE, " ")
        if (atLineStart || spaceEnded != null) text = text.removePrefix(" ")
        texts[node] = text

        if (text.isNotEmpty()) {
            atLineStart = false
            spaceEnded = node.takeIf { text.endsWith(' ') }
        }
    }

    private fun keep(element: HapElement) {
        for (child in element.children) {
            when (child) {
                is HapText -> texts[child] = DotNetText.htmlDecode(child.raw)!!
                is HapElement -> keep(child)
                is HapComment -> {}
            }
        }
    }

    private fun endLine() {
        spaceEnded?.let { texts[it] = texts.getValue(it).removeSuffix(" ") }
        spaceEnded = null
        atLineStart = true
    }

    private companion object {
        val WHITESPACE = Regex("[ \\t\\r\\n\\u000C]+")

        val BLOCKS = setOf(
            "p", "h1", "h2", "h3", "h4", "h5", "h6", "blockquote", "ul", "ol", "li", "pre", "hr", "div", "figure",
            "table", "thead", "tbody", "tr", "th", "td",
        )
    }
}
