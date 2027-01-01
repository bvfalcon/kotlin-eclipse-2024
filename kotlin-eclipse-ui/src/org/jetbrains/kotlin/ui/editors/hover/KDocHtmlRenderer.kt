package org.jetbrains.kotlin.ui.editors.hover

import org.jetbrains.kotlin.kdoc.parser.KDocKnownTag
import org.jetbrains.kotlin.kdoc.psi.impl.KDocSection
import org.jetbrains.kotlin.kdoc.psi.impl.KDocTag

/** Shows a KDoc comment in the same form as the Java editor shows Javadoc: a description and a list of tags. */
internal object KDocHtmlRenderer {

    private val titles = linkedMapOf(
        KDocKnownTag.RECEIVER to "Receiver:",
        KDocKnownTag.PARAM to "Parameters:",
        KDocKnownTag.PROPERTY to "Properties:",
        KDocKnownTag.CONSTRUCTOR to "Constructor:",
        KDocKnownTag.RETURN to "Returns:",
        KDocKnownTag.THROWS to "Throws:",
        KDocKnownTag.SINCE to "Since:",
        KDocKnownTag.AUTHOR to "Author:",
        KDocKnownTag.SAMPLE to "Sample:",
        KDocKnownTag.SEE to "See Also:"
    )

    private val codeBlock = Regex("(?m)^[ \\t]*(```|~~~).*\\n([\\s\\S]*?)(?:^[ \\t]*\\1[ \\t]*$|\\z)")
    private val inlineCode = Regex("(`+)(.+?)\\1", RegexOption.DOT_MATCHES_ALL)
    private val link = Regex("\\[([^\\[\\]]+)](?:\\[([^\\[\\]]+)]|\\(([^()\\s]+)\\))?")
    private val blankLines = Regex("\\n[ \\t]*\\n\\s*")

    // Everything else, for example List<String>, is a text
    private val escapedHtmlTag = Regex("&lt;(/?(?:b|i|em|strong|code|pre|p|br|ul|ol|li|a(?: href=\"[^\"]*\")?)\\s*/?)&gt;")

    /**
     * @param content the part of the comment which describes the element, it can be a tag like `@param`
     * @param sections all the sections of the comment related to the element
     */
    fun render(content: KDocTag, sections: List<KDocSection>): String = buildString {
        append("<p>").append(toHtml(content.getContent())).append("</p>")

        // A single tag describes a parameter or a property, other tags of the comment aren't about it
        if (content is KDocSection) {
            appendTags(collectTags(content, sections))
        }
    }

    private fun collectTags(content: KDocSection, sections: List<KDocSection>): List<KDocTag> =
        (listOf(content) + sections).distinct()
            .flatMap { it.children.filterIsInstance<KDocTag>() }
            // A section like @property contains its own tag, which is already shown as the description
            .filterNot { content.name != null && it.name == content.name && it.getSubjectName() == content.getSubjectName() }

    private fun StringBuilder.appendTags(tags: List<KDocTag>) {
        val groups = tags
            .filter { it.knownTag != KDocKnownTag.SUPPRESS && it.name != null }
            .groupBy { titles[if (it.knownTag == KDocKnownTag.EXCEPTION) KDocKnownTag.THROWS else it.knownTag] ?: "@${it.name}" }
        if (groups.isEmpty()) return

        append("<dl>")
        (titles.values.filter { it in groups } + groups.keys.filter { it !in titles.values }).forEach { title ->
            append("<dt>").append(escape(title)).append("</dt>")
            groups.getValue(title).forEach { append("<dd>").append(renderTag(it)).append("</dd>") }
        }
        append("</dl>")
    }

    private fun renderTag(tag: KDocTag): String {
        val subject = tag.getSubjectName()?.let { "<b>${escape(it)}</b>" }
        val text = toHtml(tag.getContent()).takeIf { it.isNotEmpty() }
        return listOfNotNull(subject, text).joinToString(" ")
    }

    /** Supports only the most used part of Markdown: code, links and paragraphs. */
    private fun toHtml(markdown: String): String {
        // Code is replaced with placeholders, because nothing should be changed inside of it
        val code = mutableListOf<String>()
        fun placeholder(html: String): String {
            code += html
            return "\u0000${code.lastIndex}\u0000"
        }

        val text = markdown.trim()
            .replace(codeBlock) { placeholder("<pre>${escape(it.groupValues[2].trimEnd())}</pre>") }
            .replace(inlineCode) { placeholder("<code>${escape(it.groupValues[2].trim())}</code>") }

        return escape(text)
            .replace(escapedHtmlTag, "<$1>")
            .replace(link) {
                val (label, _, url) = it.destructured
                if (url.isEmpty()) "<code>$label</code>" else "$label ($url)"
            }
            .replace(blankLines, "</p><p>")
            .replace(Regex("\u0000(\\d+)\u0000")) { code[it.groupValues[1].toInt()] }
    }

    private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
}
