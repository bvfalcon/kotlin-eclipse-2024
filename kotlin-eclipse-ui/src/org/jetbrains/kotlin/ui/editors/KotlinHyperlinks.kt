package org.jetbrains.kotlin.ui.editors

import org.eclipse.core.runtime.IProgressMonitor
import org.eclipse.jdt.core.Flags
import org.eclipse.jdt.core.IJavaElement
import org.eclipse.jdt.core.IJavaProject
import org.eclipse.jdt.core.IMethod
import org.eclipse.jdt.core.IType
import org.eclipse.jdt.internal.ui.javaeditor.EditorUtility
import org.eclipse.jdt.ui.JavaElementLabelProvider
import org.eclipse.jdt.ui.JavaUI
import org.eclipse.jface.dialogs.MessageDialog
import org.eclipse.jface.dialogs.ProgressMonitorDialog
import org.eclipse.jface.operation.IRunnableWithProgress
import org.eclipse.jface.text.IRegion
import org.eclipse.jface.text.hyperlink.IHyperlink
import org.eclipse.jface.viewers.ArrayContentProvider
import org.eclipse.jface.window.Window
import org.eclipse.ui.PlatformUI
import org.eclipse.ui.dialogs.ListDialog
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
        link("Open Implementation") { openImplementation(descriptor, javaProject) }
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

private fun openImplementation(descriptor: DeclarationDescriptor, javaProject: IJavaProject) {
    val shell = PlatformUI.getWorkbench().activeWorkbenchWindow.shell
    val element = findJavaElement(descriptor, javaProject)

    var implementations = emptyList<IJavaElement>()
    if (element != null) {
        ProgressMonitorDialog(shell).run(true, true, IRunnableWithProgress { monitor ->
            implementations = findImplementations(element, monitor)
        })
    }

    val selected = when (implementations.size) {
        0 -> {
            MessageDialog.openInformation(shell, "Open Implementation", "No implementations were found")
            null
        }

        1 -> implementations.single()
        else -> ListDialog(shell).run {
            setTitle("Open Implementation")
            setMessage("Select an implementation to open")
            setContentProvider(ArrayContentProvider.getInstance())
            setLabelProvider(
                JavaElementLabelProvider(
                    JavaElementLabelProvider.SHOW_DEFAULT or JavaElementLabelProvider.SHOW_POST_QUALIFIED
                )
            )
            setInput(implementations.toTypedArray())
            if (open() == Window.OK) result?.firstOrNull() as? IJavaElement else null
        }
    } ?: return

    // A Kotlin editor selects the declaration while it is opened
    val editorPart = EditorUtility.openInEditor(selected, true)
    if (!EclipseJavaElementUtil.isKotlinLightClass(selected)) {
        JavaUI.revealInEditor(editorPart, selected)
    }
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

private fun findImplementations(element: IJavaElement, monitor: IProgressMonitor): List<IJavaElement> =
    when (element) {
        is IType -> element.newTypeHierarchy(monitor).getAllSubtypes(element).toList()
        is IMethod -> element.declaringType.newTypeHierarchy(monitor)
            .getAllSubtypes(element.declaringType)
            .mapNotNull { type -> type.findMethods(element)?.firstOrNull { !Flags.isAbstract(it.flags) } }

        else -> emptyList()
    }
