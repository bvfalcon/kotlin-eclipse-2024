package org.jetbrains.kotlin.ui.editors.hover

import com.intellij.psi.PsiElement
import com.intellij.psi.util.PsiTreeUtil
import org.eclipse.debug.core.DebugException
import org.eclipse.debug.core.model.IVariable
import org.eclipse.debug.ui.DebugUITools
import org.eclipse.jdt.debug.core.IJavaObject
import org.eclipse.jdt.debug.core.IJavaStackFrame
import org.eclipse.jdt.debug.core.IJavaThread
import org.eclipse.jdt.debug.core.IJavaValue
import org.eclipse.jdt.debug.core.IJavaVariable
import org.eclipse.jdt.internal.debug.core.logicalstructures.JDIPlaceholderVariable
import org.eclipse.jdt.internal.debug.ui.ExpressionInformationControlCreator
import org.eclipse.jface.text.BadLocationException
import org.eclipse.jface.text.IInformationControlCreator
import org.jetbrains.kotlin.eclipse.ui.utils.getOffsetByDocument
import org.jetbrains.kotlin.psi.psiUtil.parents
import org.jetbrains.kotlin.psi.KtCallExpression
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtDestructuringDeclarationEntry
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtExpression
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtImportDirective
import org.jetbrains.kotlin.psi.KtLabelReferenceExpression
import org.jetbrains.kotlin.psi.KtNameReferenceExpression
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtPackageDirective
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtQualifiedExpression
import org.jetbrains.kotlin.psi.KtSimpleNameStringTemplateEntry
import org.jetbrains.kotlin.psi.KtThisExpression
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.psi.KtValueArgumentName
import org.jetbrains.kotlin.ui.editors.KotlinEditor

/**
 * Shows the value of a variable while a program is suspended, like the hover of the Java debugger does.
 *
 * Only variables and fields are read, code of the program is never executed. That's why properties
 * without a backing field have no value here.
 */
class KotlinDebugTextHover : KotlinEditorTextHover<IVariable> {

    override val hoverPriority: Int
        get() = 0

    override fun isAvailable(hoverData: HoverData): Boolean = getSelectedFrame() != null

    override fun getHoverControlCreator(editor: KotlinEditor): IInformationControlCreator =
        ExpressionInformationControlCreator()

    override fun getHoverInfo(hoverData: HoverData): IVariable? {
        val frame = getSelectedFrame() ?: return null
        val element = when (val hovered = hoverData.hoverElement) {
            is KtSimpleNameStringTemplateEntry -> hovered.expression ?: return null
            else -> hovered
        }

        return try {
            VariableFinder(frame, hoverData.editor).find(element)
        } catch (e: DebugException) {
            // The program has been resumed or terminated in the meantime
            null
        }
    }

    private fun getSelectedFrame(): IJavaStackFrame? =
        DebugUITools.getDebugContext()?.getAdapter(IJavaStackFrame::class.java)?.takeIf { it.isSuspended }
}

private class VariableFinder(private val selectedFrame: IJavaStackFrame, private val editor: KotlinEditor) {

    fun find(element: KtElement): IVariable? = when (element) {
        is KtProperty, is KtParameter, is KtDestructuringDeclarationEntry ->
            (element as KtNamedDeclaration).name?.let { findByName(it, element) }
        is KtThisExpression -> findThis(element)
        is KtLabelReferenceExpression -> null
        is KtNameReferenceExpression -> findReference(element)
        else -> null
    }

    private fun findReference(reference: KtNameReferenceExpression): IVariable? {
        val parent = reference.parent
        if (parent is KtThisExpression) return findThis(parent)
        if (parent is KtUserType || parent is KtValueArgumentName) return null
        if (parent is KtCallExpression && parent.calleeExpression == reference) return null
        if (reference.parents.any { it is KtImportDirective || it is KtPackageDirective }) return null

        val name = reference.getReferencedName()
        if (parent is KtQualifiedExpression && parent.selectorExpression == reference) {
            val receiver = findReceiver(parent.receiverExpression)?.value as? IJavaObject ?: return null
            return if (receiver.isNull) null else receiver.getField(name, false)
        }
        return findByName(name, reference)
    }

    private fun findReceiver(receiver: KtExpression): IVariable? = when (receiver) {
        is KtQualifiedExpression -> receiver.selectorExpression?.let(::find)
        else -> find(receiver)
    }

    private fun findThis(expression: KtThisExpression): IVariable? {
        if (expression.getLabelName() != null) return null
        return framesOf(expression).firstNotNullOfOrNull(::getThis)?.let { JDIPlaceholderVariable("this", it) }
    }

    private fun findByName(name: String, element: KtElement): IVariable? {
        val frames = framesOf(element)
        val function = getOutermostFunction(element)
        if (function != null) {
            frames.firstNotNullOfOrNull { findLocal(it, name) }?.let { return it }
            // Don't mix up a variable that doesn't exist yet with a property having the same name
            if (declaresLocal(function, name)) return null
        }

        return frames.ifEmpty { framesOfClass(element) }.firstNotNullOfOrNull { frame ->
            getThis(frame)?.getField(name, false) ?: frame.referenceType?.getField(name)
        }
    }

    /** Frames of the function the element is in. A function has several ones if it has called its own lambda. */
    private fun framesOf(element: KtElement): List<IJavaStackFrame> {
        val function = getOutermostFunction(element) ?: return emptyList()
        val lines = getLines(function) ?: return emptyList()
        return framesOfFile(element.containingKtFile).filter { it.lineNumber in lines }
    }

    private fun framesOfClass(element: KtElement): List<IJavaStackFrame> {
        val containingClass = PsiTreeUtil.getParentOfType(element, KtClassOrObject::class.java)
        val lines = getLines(containingClass ?: element.containingKtFile) ?: return emptyList()
        return framesOfFile(element.containingKtFile).filter { it.lineNumber in lines }
    }

    /** The selected frame goes first, then its callers. */
    private fun framesOfFile(file: KtFile): List<IJavaStackFrame> {
        val fileName = file.name.substringAfterLast('/')
        val packageName = file.packageFqName.asString()
        val callers = (selectedFrame.thread as? IJavaThread)?.stackFrames.orEmpty()
            .filterIsInstance<IJavaStackFrame>()
            .dropWhile { it != selectedFrame }
            .drop(1)

        return (listOf(selectedFrame) + callers).filter {
            !it.isNative && it.sourceName == fileName
                    && it.declaringTypeName.substringBeforeLast('.', "") == packageName
        }
    }

    private fun findLocal(frame: IJavaStackFrame, name: String): IVariable? {
        val locals = frame.localVariables.toList()
        val variable = locals.lastOrNull { it.name == name }
            ?: locals.lastOrNull { it.name == "$$name" } // captured by a lambda
            ?: locals.lastOrNull { it.name.startsWith("$name\$iv") } // belongs to an inlined function
            ?: frame.`this`?.getField("$$name", false) // captured by an object
            ?: return null

        val value = variable.value as? IJavaValue ?: return variable
        val actualValue = unwrapReference(value)
        return if (variable.name == name && actualValue === value) variable
        else JDIPlaceholderVariable(name, actualValue)
    }

    /** Lambdas are compiled to static methods which get the outer object as a parameter. */
    private fun getThis(frame: IJavaStackFrame): IJavaObject? =
        frame.`this` ?: frame.localVariables.find { it.name == "this$0" }?.value as? IJavaObject

    /** Variables changed in lambdas are kept in objects like kotlin.jvm.internal.Ref$IntRef. */
    private fun unwrapReference(value: IJavaValue): IJavaValue {
        if (value !is IJavaObject || value.isNull) return value
        if (value.javaType?.name?.startsWith("kotlin.jvm.internal.Ref$") != true) return value
        return (value.getField("element", false) as? IJavaVariable)?.value as? IJavaValue ?: value
    }

    private fun getOutermostFunction(element: PsiElement): KtDeclaration? {
        // Local variables aren't visible outside of the topmost declaration which isn't a class
        val containers = generateSequence(element.parent) { it.parent }.takeWhile { it !is KtFile }.toList()
        val member = (listOf(element) + containers).lastOrNull { it is KtDeclaration && it !is KtClassOrObject
                && (it.parent is KtFile || it.parent?.parent is KtClassOrObject) && !isInsideFunction(it) }
        return (member as? KtDeclaration)?.takeUnless { it == element && it is KtProperty }
    }

    private fun isInsideFunction(element: PsiElement): Boolean =
        generateSequence(element.parent) { it.parent }.any { it is KtDeclaration && it !is KtClassOrObject && it !is KtFile }

    private fun declaresLocal(function: KtDeclaration, name: String): Boolean =
        PsiTreeUtil.findChildrenOfType(function, KtNamedDeclaration::class.java).any {
            it.name == name && (it is KtProperty || it is KtParameter || it is KtDestructuringDeclarationEntry)
        }

    private fun getLines(element: PsiElement): IntRange? {
        val document = editor.document
        return try {
            val range = element.textRange
            val start = document.getLineOfOffset(element.getOffsetByDocument(document, range.startOffset))
            val end = document.getLineOfOffset(element.getOffsetByDocument(document, range.endOffset))
            start + 1..end + 1
        } catch (e: BadLocationException) {
            null
        }
    }
}
