package org.jetbrains.kotlin.ui.editors

import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtClass
import org.eclipse.jdt.ui.PreferenceConstants
import org.eclipse.jdt.ui.text.IJavaPartitions
import org.eclipse.jface.text.DocumentCommand
import org.eclipse.jface.text.IAutoEditStrategy
import org.eclipse.jface.text.IDocument
import org.eclipse.jface.text.TextUtilities
import org.jetbrains.kotlin.core.log.KotlinLogger
import org.jetbrains.kotlin.psi.KtDeclarationWithBody
import org.jetbrains.kotlin.psi.KtFunction
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.psi.KtSecondaryConstructor
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.ui.formatter.createKtFile
import org.jetbrains.kotlin.ui.formatter.createPsiFactory

private const val COMMENT_START = "/*"
private const val KDOC_START = "/**"
private const val COMMENT_END = "*/"

/**
 * Handles Enter inside of comments the same way as the Java editor does: closes a new comment, adds tags
 * for parameters and the result of the function or for properties of the data class below it, and starts next
 * lines of a comment with an asterisk.
 *
 * It's controlled by the settings of the Java editor (Java > Editor > Typing).
 */
class KDocAutoEditStrategy(private val editor: KotlinEditor) : IAutoEditStrategy {

    override fun customizeDocumentCommand(document: IDocument, command: DocumentCommand) {
        if (!command.doit || command.length != 0 || command.offset < 0) return
        if (command.text == null || TextUtilities.equals(document.legalLineDelimiters, command.text) < 0) return

        val line = document.getLineInformationOfOffset(command.offset)
        val beforeCaret = document.get(line.offset, command.offset - line.offset)
        val afterCaret = document.get(command.offset, line.offset + line.length - command.offset)

        val indent = beforeCaret.takeWhile { it.isWhitespace() }
        val content = beforeCaret.substring(indent.length)

        when {
            content.startsWith(COMMENT_START) ->
                editFirstLine(document, command, indent, content, afterCaret)

            content.startsWith("*") && !content.startsWith(COMMENT_END) && isInsideComment(document, command.offset) ->
                if (afterCaret.trimStart().startsWith(COMMENT_END)) {
                    command.length = afterCaret.length - afterCaret.trimStart().length
                    command.text += indent
                } else {
                    val space = content.drop(1).takeWhile { it == ' ' || it == '\t' }.ifEmpty { " " }
                    command.text += "$indent*$space"
                }
        }
    }

    // A line of code can start with an asterisk too
    private fun isInsideComment(document: IDocument, offset: Int): Boolean =
        TextUtilities.getContentType(document, IJavaPartitions.JAVA_PARTITIONING, offset, true).let {
            it == IJavaPartitions.JAVA_DOC || it == IJavaPartitions.JAVA_MULTI_LINE_COMMENT
        }

    private fun editFirstLine(
        document: IDocument, command: DocumentCommand, indent: String, content: String, afterCaret: String
    ) {
        // The comment is already finished before the caret
        if (content.indexOf(COMMENT_END, COMMENT_START.length) >= 0) return

        val lineDelimiter = command.text
        val firstLine = "$lineDelimiter$indent * "

        val commentStart = command.offset - content.length
        val closedAfterCaret = afterCaret.trim() == COMMENT_END
        val preferences = PreferenceConstants.getPreferenceStore()

        if (!closedAfterCaret &&
            (isClosed(document, commentStart) || !preferences.getBoolean(PreferenceConstants.EDITOR_CLOSE_JAVADOCS))) {
            command.text = firstLine
            return
        }

        val tags = if (content.startsWith(KDOC_START) && preferences.getBoolean(PreferenceConstants.EDITOR_ADD_JAVADOC_TAGS)) {
            getTags(document, commentStart, command.offset + afterCaret.length)
        } else {
            emptyList()
        }

        val text = if (closedAfterCaret) "" else afterCaret.trim()
        command.length = afterCaret.length
        command.caretOffset = command.offset + firstLine.length
        command.shiftsCaret = false
        command.text = buildString {
            append(firstLine).append(text)
            tags.forEach { append(firstLine).append(it) }
            append("$lineDelimiter$indent $COMMENT_END")
        }
    }

    /** Comments can be nested in Kotlin, so an unfinished one takes the following comments in. */
    private fun isClosed(document: IDocument, commentStart: Int): Boolean {
        val text = document.get()
        var depth = 1
        var offset = commentStart + COMMENT_START.length
        while (offset < text.length) {
            when {
                text.startsWith(COMMENT_START, offset) -> {
                    depth++
                    offset += COMMENT_START.length
                }
                text.startsWith(COMMENT_END, offset) -> {
                    depth--
                    // It may be a string with something like "*/*" in the code below
                    if (depth == 0) return !isInsideString(text, offset)
                    offset += COMMENT_END.length
                }
                else -> offset++
            }
        }

        return false
    }

    private fun isInsideString(text: String, offset: Int): Boolean =
        text.substring(text.lastIndexOf('\n', offset) + 1, offset).count { it == '"' } % 2 == 1

    private fun getTags(document: IDocument, commentStart: Int, commentEnd: Int): List<String> {
        val declaration = try {
            findDeclaration(document.get(), commentStart, commentEnd)
        } catch (e: Exception) {
            KotlinLogger.logError("Could not get tags for a comment", e)
            null
        }

        return when (declaration) {
            is KtFunction -> getFunctionTags(declaration)
            is KtClass -> getDataClassTags(declaration)
            else -> emptyList()
        }
    }

    private fun getFunctionTags(function: KtFunction): List<String> {
        val parameters = function.typeParameters.mapNotNull { it.name } + function.valueParameters.mapNotNull { it.name }
        return parameters.map { "@param $it" } + if (returnsValue(function)) listOf("@return") else emptyList()
    }

    // In KDoc properties declared in a constructor are described by their own tag
    private fun getDataClassTags(dataClass: KtClass): List<String> =
        dataClass.typeParameters.mapNotNull { it.name }.map { "@param $it" } +
                dataClass.primaryConstructorParameters.mapNotNull { parameter ->
                    parameter.name?.let { if (parameter.hasValOrVar()) "@property $it" else "@param $it" }
                }

    /** Looks for a function or a data class right after the comment, which is excluded, because the code below is a part of it for now. */
    private fun findDeclaration(text: String, commentStart: Int, commentEnd: Int): KtDeclaration? {
        val file = editor.eclipseFile ?: return null

        val textBefore = text.substring(0, commentStart).replace("\r\n", "\n")
        val textAfter = text.substring(commentEnd).replace("\r\n", "\n")
        val offset = textBefore.length + textAfter.indexOfFirst { !it.isWhitespace() }.also { if (it < 0) return null }

        val ktFile = createKtFile(textBefore + textAfter, createPsiFactory(file), file.name)
        return ktFile.findElementAt(offset)
            ?.parents
            ?.takeWhile { it.textRange.startOffset == offset }
            ?.filterIsInstance<KtDeclaration>()
            ?.firstOrNull { it is KtNamedFunction || it is KtSecondaryConstructor || it is KtClass && it.isData() }
            ?.takeIf { it.docComment == null }
    }

    private fun returnsValue(function: KtFunction): Boolean {
        if (function !is KtNamedFunction) return false

        val type = function.typeReference?.text ?: return isExpressionBody(function)
        return type.removePrefix("kotlin.") !in setOf("Unit", "Nothing")
    }

    private fun isExpressionBody(function: KtDeclarationWithBody) = function.hasBody() && !function.hasBlockBody()
}
