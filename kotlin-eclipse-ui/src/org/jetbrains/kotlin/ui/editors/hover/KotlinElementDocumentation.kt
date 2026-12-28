package org.jetbrains.kotlin.ui.editors.hover

import com.intellij.psi.util.PsiTreeUtil
import org.eclipse.core.resources.ResourcesPlugin
import org.eclipse.jdt.core.IJavaElement
import org.eclipse.jdt.core.IMethod
import org.jetbrains.kotlin.core.filesystem.KotlinLightClassManager
import org.jetbrains.kotlin.core.log.KotlinLogger
import org.jetbrains.kotlin.core.resolve.lang.java.structure.EclipseJavaElementUtil
import org.jetbrains.kotlin.idea.kdoc.findKDoc
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.ui.editors.quickassist.resolveToDescriptor
import org.jetbrains.kotlin.ui.navigation.findKotlinDeclaration
import org.jetbrains.kotlin.ui.navigation.getFqName

/** KDoc of declarations for the Java editor, which sees them as compiled classes without sources. */
object KotlinElementDocumentation {

    private val metadataAnnotation = Regex("@<a [^>]*>Metadata</a>.*?<br>", RegexOption.DOT_MATCHES_ALL)

    /** @return KDoc as HTML, or null if the element isn't written in Kotlin in the workspace or isn't documented */
    @JvmStatic
    fun getHtml(element: IJavaElement): String? =
        try {
            getSourceFiles(element)?.let { files ->
                val declaration = files.firstNotNullOfOrNull { findKotlinDeclaration(element, it) as? KtDeclaration }
                    ?: files.firstNotNullOfOrNull { findUnmatchedDeclaration(element, it) }
                // As in IntelliJ, a constructor without a comment of its own is described by the comment of the class
                declaration?.let { render(it) }
                    ?: files.firstNotNullOfOrNull { findConstructedClass(element, it) }?.let { render(it) }
            }
        } catch (e: RuntimeException) {
            KotlinLogger.logError("Could not get KDoc for ${element.elementName}", e)
            null
        }

    /** The annotation which the compiler adds to every class is long and means nothing to a reader */
    @JvmStatic
    fun removeMetadataAnnotation(header: StringBuilder, start: Int) {
        val annotations = header.substring(start)
        header.replace(start, header.length, annotations.replace(metadataAnnotation, ""))
    }

    private fun getSourceFiles(element: IJavaElement): List<KtFile>? {
        if (!EclipseJavaElementUtil.isKotlinLightClass(element)) return null

        val resource = ResourcesPlugin.getWorkspace().root.findMember(element.path) ?: return null
        return KotlinLightClassManager.getInstance(resource.project).getSourceFiles(resource.fullPath.toFile())
    }

    // Accessors of a property declared in a primary constructor have no declarations of their own, and static
    // members made by @JvmStatic are declared in the companion object
    private fun findUnmatchedDeclaration(element: IJavaElement, file: KtFile): KtDeclaration? {
        if (element !is IMethod) return null

        val name = element.elementName
        val names = listOfNotNull(
            name,
            name.takeIf { it.startsWith("get") || it.startsWith("set") }?.drop(3)?.replaceFirstChar { it.lowercaseChar() }
        )
        val type = findClass(element, file) ?: return null

        return type.primaryConstructorParameters.firstOrNull { it.hasValOrVar() && it.name in names }
            ?: type.companionObjects.flatMap { it.declarations }
                .filterIsInstance<KtNamedDeclaration>()
                .firstOrNull { it.name in names }
    }

    private fun findConstructedClass(element: IJavaElement, file: KtFile): KtDeclaration? =
        if (element is IMethod && element.isConstructor) findClass(element, file) else null

    private fun findClass(member: IMethod, file: KtFile): KtClassOrObject? {
        val className = member.declaringType.getFqName()
        return PsiTreeUtil.findChildrenOfType(file, KtClassOrObject::class.java).firstOrNull { it.fqName == className }
    }

    private fun render(declaration: KtDeclaration): String? =
        // Unlike the comment of the declaration itself, this also finds tags of the class like @property
        declaration.resolveToDescriptor()?.findKDoc()?.let { KDocHtmlRenderer.render(it.contentTag, it.sections) }
            ?: declaration.docComment?.let { KDocHtmlRenderer.render(it.getDefaultSection(), it.getAllSections()) }
}
