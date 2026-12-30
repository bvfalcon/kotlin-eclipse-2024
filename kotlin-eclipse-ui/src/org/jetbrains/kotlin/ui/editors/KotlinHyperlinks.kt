package org.jetbrains.kotlin.ui.editors

import org.eclipse.core.runtime.IProgressMonitor
import org.eclipse.jdt.core.Flags
import org.eclipse.jdt.core.IJavaElement
import org.eclipse.jdt.core.IJavaProject
import org.eclipse.jdt.core.IMethod
import org.eclipse.jdt.core.IType
import org.eclipse.jdt.internal.ui.javaeditor.EditorUtility
import org.eclipse.jdt.ui.JavaUI
import org.eclipse.jface.dialogs.MessageDialog
import org.eclipse.jface.text.IRegion
import org.eclipse.jface.text.hyperlink.IHyperlink
import org.eclipse.ui.PlatformUI
import org.jetbrains.kotlin.core.log.KotlinLogger
import org.jetbrains.kotlin.builtins.KotlinBuiltIns
import org.jetbrains.kotlin.core.model.sourceElementsToLightElements
import org.jetbrains.kotlin.core.resolve.lang.java.structure.EclipseJavaElementUtil
import org.jetbrains.kotlin.descriptors.CallableMemberDescriptor
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.ConstructorDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.FunctionDescriptor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.VariableDescriptor
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.ui.editors.navigation.getElementWithSource
import org.jetbrains.kotlin.ui.editors.navigation.gotoElement

private class KotlinHyperlink(
    private val region: IRegion,
    private val label: String,
    private val action: () -> Unit
) : IHyperlink {
    override fun getHyperlinkRegion(): IRegion = region

    override fun getTypeLabel(): String? = null

    override fun getHyperlinkText(): String = label

    override fun open() = action()
}

/**
 * The links which the Java editor offers besides the declaration. Nothing is searched here: the links are shown
 * while the mouse moves, so the search starts only when one of them is chosen.
 */
internal fun additionalHyperlinks(
    descriptor: DeclarationDescriptor,
    region: IRegion,
    editor: KotlinEditor,
    fromElement: KtElement,
    javaProject: IJavaProject
): List<IHyperlink> {
    val links = mutableListOf<IHyperlink>()
    fun link(label: String, action: () -> Unit) {
        links += KotlinHyperlink(region, label, action)
    }

    fun goto(target: DeclarationDescriptor) = gotoElement(target, fromElement, editor, javaProject)

    if (descriptor.canBeImplemented()) {
        link("Open Implementation") { openImplementation(descriptor, javaProject, region, editor) }
    }

    if (descriptor is CallableMemberDescriptor && descriptor !is ConstructorDescriptor) {
        descriptor.overriddenDescriptors.firstOrNull()?.let { overridden ->
            link("Open Super Implementation") { goto(overridden) }
        }
    }

    when (descriptor) {
        is ConstructorDescriptor -> {}
        is FunctionDescriptor -> descriptor.returnType?.classToOpen()?.let { type ->
            link("Open Return Type") { goto(type) }
        }

        is VariableDescriptor -> descriptor.type.classToOpen()?.let { type ->
            link("Open Declared Type") { goto(type) }
        }
    }

    return links
}

private fun DeclarationDescriptor.canBeImplemented(): Boolean = when (this) {
    is ClassDescriptor -> modality != Modality.FINAL
    is ConstructorDescriptor -> false
    is CallableMemberDescriptor -> modality != Modality.FINAL &&
            (containingDeclaration as? ClassDescriptor)?.let { it.modality != Modality.FINAL } == true

    else -> false
}

private fun KotlinType.classToOpen(): ClassDescriptor? =
    (constructor.declarationDescriptor as? ClassDescriptor)
        ?.takeUnless { KotlinBuiltIns.isUnit(this) || KotlinBuiltIns.isNothing(this) }

private fun openImplementation(
    descriptor: DeclarationDescriptor,
    javaProject: IJavaProject,
    region: IRegion,
    editor: KotlinEditor
) {
    val shell = PlatformUI.getWorkbench().activeWorkbenchWindow.shell
    val element = findJavaElement(descriptor, javaProject)

    var subtypes = emptyList<Subtype>()
    // A dialog is shown only when the search takes long, a usual one ends before it could be read
    PlatformUI.getWorkbench().progressService.busyCursorWhile { monitor ->
        val found = element?.let { findSubtypes(it, monitor) }.orEmpty()
        // Sources are more reliable than the index, so their results come first
        val fromSources = findKotlinSubtypes(descriptor, javaProject, monitor)
        subtypes = (fromSources + found).distinctBy { it.name }

        val missed = fromSources.map { it.name } - found.mapTo(hashSetOf()) { it.name }
        if (missed.isNotEmpty()) {
            KotlinLogger.logWarning("The Java search has missed implementations of $descriptor: $missed")
        }
    }

    // Subtypes which only inherit the method are shown in the tree, but they are not implementations of it
    val isMethod = element is IMethod || descriptor is CallableMemberDescriptor
    val implementations = if (isMethod) {
        subtypes.filterNot { it.isMemberAbstract }.mapNotNull { it.member }
    } else {
        subtypes.map { it.type }
    }

    val selected = when (implementations.size) {
        0 -> {
            // An empty result is often right, the details tell it apart from a failed search
            val binFolder = javaProject.project.getFolder("kotlin_bin")
            KotlinLogger.logWarning(
                "No implementations of $descriptor\n" +
                        "project=${javaProject.elementName}, element=${element?.handleIdentifier}, " +
                        "exists=${element?.exists()}, kotlin_bin exists=${binFolder.exists()}, " +
                        "linked=${binFolder.isLinked}"
            )
            MessageDialog.openInformation(shell, "Open Implementation", "No implementations were found")
            null
        }

        1 -> implementations.single()
        else -> {
            showImplementations(descriptor, element, subtypes, javaProject, region, editor)
            null
        }
    } ?: return

    openImplementationElement(selected)
}

private fun openImplementationElement(element: IJavaElement) {
    // A Kotlin editor selects the declaration while it is opened
    val editorPart = EditorUtility.openInEditor(element, true)
    if (!EclipseJavaElementUtil.isKotlinLightClass(element)) {
        JavaUI.revealInEditor(editorPart, element)
    }
}

private fun showImplementations(
    descriptor: DeclarationDescriptor,
    element: IJavaElement?,
    subtypes: List<Subtype>,
    javaProject: IJavaProject,
    region: IRegion,
    editor: KotlinEditor
) {
    val viewer = editor.javaEditor.viewer ?: return
    val base = element
        ?: ((descriptor as? ClassDescriptor) ?: descriptor.containingDeclaration as? ClassDescriptor)
            ?.let { javaProject.findType(it.fqNameSafe.asString()) }
        ?: return

    val isMethod = element is IMethod || descriptor is CallableMemberDescriptor
    KotlinImplementationsPopup(
        viewer.textWidget, viewer, region, base, subtypes, isMethod, ::openImplementationElement
    ).open()
}

private fun findJavaElement(descriptor: DeclarationDescriptor, javaProject: IJavaProject): IJavaElement? {
    val source = getElementWithSource(descriptor, javaProject.project)
    source?.let { sourceElementsToLightElements(listOf(it)) }
        ?.firstOrNull { it is IType || it is IMethod }
        ?.let { return it }

    // Declarations from libraries are found by their names
    return when (descriptor) {
        is ClassDescriptor -> javaProject.findType(descriptor.fqNameSafe.asString())
        is FunctionDescriptor -> (descriptor.containingDeclaration as? ClassDescriptor)
            ?.let { javaProject.findType(it.fqNameSafe.asString()) }
            ?.methods
            ?.firstOrNull {
                it.elementName == descriptor.name.asString() && it.numberOfParameters == descriptor.valueParameters.size
            }

        else -> null
    }
}

// What the Java search knows about subtypes
private fun findSubtypes(element: IJavaElement, monitor: IProgressMonitor): List<Subtype> {
    val method = element as? IMethod
    val base = method?.declaringType ?: element as? IType ?: return emptyList()
    val hierarchy = base.newTypeHierarchy(monitor)

    return hierarchy.getAllSubtypes(base).map { type ->
        val member = method?.let { type.findMethods(it)?.firstOrNull() }
        Subtype(
            type,
            hierarchy.getSupertypes(type).map { it.getFullyQualifiedName('.') },
            member,
            member != null && Flags.isAbstract(member.flags)
        )
    }
}
