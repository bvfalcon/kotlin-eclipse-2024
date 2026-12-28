package org.jetbrains.kotlin.ui.editors.annotations

import org.eclipse.core.resources.IFile
import org.eclipse.jdt.core.JavaCore
import org.eclipse.jdt.internal.ui.JavaPluginImages
import org.eclipse.jface.action.Action
import org.eclipse.jface.resource.ImageDescriptor
import org.eclipse.jface.text.Position
import org.eclipse.jface.text.source.Annotation
import org.eclipse.jface.text.source.IAnnotationModel
import org.eclipse.jface.text.source.IVerticalRulerInfo
import org.eclipse.ui.texteditor.AbstractRulerActionDelegate
import org.eclipse.ui.texteditor.IAnnotationImageProvider
import org.eclipse.ui.texteditor.ITextEditor
import org.jetbrains.kotlin.core.builder.KotlinPsiManager
import org.jetbrains.kotlin.core.resolve.KotlinAnalyzer
import org.jetbrains.kotlin.descriptors.CallableMemberDescriptor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.eclipse.ui.utils.LineEndUtil
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.psiUtil.collectDescendantsOfType
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.ui.editors.KotlinEditor
import org.jetbrains.kotlin.ui.editors.KotlinReconcilingListener
import org.jetbrains.kotlin.ui.editors.navigation.gotoElement

private const val OVERRIDE_INDICATOR_TYPE = "org.jetbrains.kotlin.ui.annotation.override"

/** Mark on the vertical ruler next to an overriding member, a click on it opens the overridden one. */
class KotlinOverrideIndicator(val isImplementing: Boolean, text: String, val open: () -> Unit) :
    Annotation(OVERRIDE_INDICATOR_TYPE, false, text)

object KotlinOverrideIndicatorReconciler : KotlinReconcilingListener {
    override fun reconcile(file: IFile, editor: KotlinEditor) {
        val ktFile = (if (editor.isScript) editor.parsedFile else KotlinPsiManager.getKotlinFileIfExist(file, editor.document.get()))
            ?: return
        val javaProject = JavaCore.create(file.project)
        val declarations = ktFile.collectDescendantsOfType<KtNamedDeclaration> { it.hasModifier(KtTokens.OVERRIDE_KEYWORD) }
        val context = if (declarations.isEmpty()) null else
            KotlinAnalyzer.analyzeFile(ktFile).analysisResult.bindingContext

        val indicators = declarations.mapNotNull { declaration ->
            // A property in a primary constructor is bound both as a parameter and as a property
            val descriptor = (if (declaration is KtParameter) context?.get(BindingContext.PRIMARY_CONSTRUCTOR_PARAMETER, declaration)
                else context?.get(BindingContext.DECLARATION_TO_DESCRIPTOR, declaration)) as? CallableMemberDescriptor
                ?: return@mapNotNull null
            val overridden = descriptor.overriddenDescriptors.firstOrNull() ?: return@mapNotNull null
            val isImplementing = overridden.modality == Modality.ABSTRACT
            val text = (if (isImplementing) "implements " else "overrides ") + overridden.fqNameSafe.asString()
            val offset = LineEndUtil.convertLfToDocumentOffset(ktFile.text, declaration.textOffset, editor.document)

            KotlinOverrideIndicator(isImplementing, text) {
                gotoElement(overridden, declaration, editor, javaProject)
            } to Position(offset)
        }.toMap<Annotation, Position>()

        AnnotationManager.updateAnnotations(editor, indicators, OVERRIDE_INDICATOR_TYPE)
    }
}

class KotlinOverrideIndicatorImageProvider : IAnnotationImageProvider {
    override fun getManagedImage(annotation: Annotation) = null

    override fun getImageDescriptorId(annotation: Annotation): String? =
        (annotation as? KotlinOverrideIndicator)?.let { if (it.isImplementing) "implements" else "overrides" }

    override fun getImageDescriptor(imageDescritporId: String): ImageDescriptor =
        if (imageDescritporId == "implements") JavaPluginImages.DESC_OBJ_IMPLEMENTS else JavaPluginImages.DESC_OBJ_OVERRIDES
}

class KotlinOverrideIndicatorRulerAction : AbstractRulerActionDelegate() {
    override fun createAction(editor: ITextEditor, rulerInfo: IVerticalRulerInfo) = object : Action() {
        override fun run() {
            val model: IAnnotationModel = editor.documentProvider?.getAnnotationModel(editor.editorInput) ?: return
            val document = editor.documentProvider.getDocument(editor.editorInput) ?: return
            val line = rulerInfo.lineOfLastMouseButtonActivity

            model.annotationIterator.asSequence()
                .filterIsInstance<KotlinOverrideIndicator>()
                .firstOrNull { indicator ->
                    val position = model.getPosition(indicator)
                    position != null && !position.isDeleted && document.getLineOfOffset(position.offset) == line
                }
                ?.open?.invoke()
        }
    }
}
