package org.jetbrains.kotlin.ui.editors.quickfix

import org.eclipse.core.resources.IFile
import org.eclipse.jdt.internal.ui.JavaPluginImages
import org.eclipse.jdt.internal.ui.javaeditor.EditorUtility
import org.eclipse.swt.graphics.Image
import com.intellij.psi.util.PsiTreeUtil
import org.jetbrains.kotlin.diagnostics.Diagnostic
import org.jetbrains.kotlin.diagnostics.Errors
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.ui.editors.KotlinEditor
import org.jetbrains.kotlin.ui.editors.quickassist.KotlinImplementMethodsProposal

/** The counterpart of "Add unimplemented methods" of the Java editor. */
object KotlinImplementMembersQuickFix : KotlinDiagnosticQuickFix {
    override val handledErrors = listOf(
        Errors.ABSTRACT_MEMBER_NOT_IMPLEMENTED,
        Errors.ABSTRACT_CLASS_MEMBER_NOT_IMPLEMENTED,
        Errors.MANY_IMPL_MEMBER_NOT_IMPLEMENTED
    )

    override fun getResolutions(diagnostic: Diagnostic): List<KotlinMarkerResolution> {
        val classOrObject = PsiTreeUtil.getNonStrictParentOfType(diagnostic.psiElement, KtClassOrObject::class.java)
            ?: return emptyList()

        return listOf(KotlinImplementMembersResolution(classOrObject))
    }
}

private class KotlinImplementMembersResolution(private val classOrObject: KtClassOrObject) : KotlinMarkerResolution {
    override fun apply(file: IFile) {
        val editor = EditorUtility.openInEditor(file, true) as? KotlinEditor ?: return
        KotlinImplementMethodsProposal(editor).apply(editor.document, classOrObject)
    }

    override fun getLabel(): String = "Add unimplemented methods"

    override fun getImage(): Image? = JavaPluginImages.get(JavaPluginImages.IMG_CORRECTION_CHANGE)
}
