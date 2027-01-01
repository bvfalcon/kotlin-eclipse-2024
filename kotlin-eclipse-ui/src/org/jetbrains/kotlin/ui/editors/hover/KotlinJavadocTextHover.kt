/*******************************************************************************
 * Copyright 2000-2016 JetBrains s.r.o.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 *
 *******************************************************************************/
package org.jetbrains.kotlin.ui.editors.hover

import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.descriptors.PackageFragmentDescriptor
import org.jetbrains.kotlin.renderer.DescriptorRenderer
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.eclipse.jdt.internal.ui.JavaPlugin
import org.eclipse.jdt.internal.ui.JavaPluginImages
import org.eclipse.jdt.internal.ui.text.java.hover.JavadocHover
import org.eclipse.jdt.internal.ui.text.java.hover.JavadocHover.loadStyleSheet
import org.eclipse.jdt.internal.ui.text.javadoc.JavadocContentAccess2
import org.eclipse.jface.internal.text.html.BrowserInformationControlInput
import org.eclipse.jface.internal.text.html.HTMLPrinter
import org.eclipse.jface.resource.ColorRegistry
import org.eclipse.jface.resource.JFaceResources
import org.eclipse.jface.text.IInformationControlCreator
import org.eclipse.swt.graphics.RGB
import org.jetbrains.kotlin.core.model.KotlinAnalysisFileCache
import org.jetbrains.kotlin.core.references.getReferenceExpression
import org.jetbrains.kotlin.core.references.resolveToSourceDeclaration
import org.jetbrains.kotlin.core.resolve.lang.java.resolver.EclipseJavaSourceElement
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.ClassKind.ANNOTATION_CLASS
import org.jetbrains.kotlin.descriptors.ClassKind.CLASS
import org.jetbrains.kotlin.descriptors.ClassKind.ENUM_CLASS
import org.jetbrains.kotlin.descriptors.ClassKind.ENUM_ENTRY
import org.jetbrains.kotlin.descriptors.ClassKind.INTERFACE
import org.jetbrains.kotlin.descriptors.ClassKind.OBJECT
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptorWithVisibility
import org.jetbrains.kotlin.descriptors.FunctionDescriptor
import org.jetbrains.kotlin.descriptors.ValueDescriptor
import org.jetbrains.kotlin.idea.kdoc.findKDoc
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.resolve.BindingContext.REFERENCE_TARGET
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.resolve.descriptorUtil.isExtension
import org.jetbrains.kotlin.resolve.descriptorUtil.isExtensionProperty
import org.jetbrains.kotlin.ui.editors.KotlinEditor
import org.jetbrains.kotlin.ui.editors.navigation.findDeclarationInParsedFile
import org.jetbrains.kotlin.ui.editors.navigation.getSourceFileForElement
import org.jetbrains.kotlin.ui.editors.quickassist.resolveToDescriptor
import java.net.URL

class KotlinJavadocTextHover : KotlinEditorTextHover<BrowserInformationControlInput> {

    private var hoverControlCreator: IInformationControlCreator? = null

    override val hoverPriority: Int
        get() = 2

    override fun getHoverInfo(hoverData: HoverData): BrowserInformationControlInput? =
        KotlinAnnotationBrowserInformationControlInput(hoverData.hoverElement)

    override fun isAvailable(hoverData: HoverData): Boolean = true

    // As in the Java editor: the hover turns into a control which can be focused, scrolled and resized when the
    // mouse is moved into it. The creator is kept, so that the control can be reused
    override fun getHoverControlCreator(editor: KotlinEditor): IInformationControlCreator? =
        hoverControlCreator ?: JavadocHover.HoverControlCreator(
            JavadocHover.PresenterControlCreator(editor.javaEditor.site)
        ).also { hoverControlCreator = it }

    private class KotlinAnnotationBrowserInformationControlInput(
        val element: KtElement,
        previousInput: BrowserInformationControlInput? = null
    ) : BrowserInformationControlInput(previousInput) {

        companion object {
            const val imageWidth = 16
            const val imageHeight = 16
            const val labelLeft = 20
            const val labelTop = 2
            val javadocStyleSheet: String by lazy { loadStyleSheet("/JavadocHoverStyleSheet.css") }
            val registry: ColorRegistry by lazy { JFaceResources.getColorRegistry() }
            val fgRGB: RGB by lazy { registry.getRGB("org.eclipse.jdt.ui.Javadoc.foregroundColor") }
            val bgRGB: RGB by lazy { registry.getRGB("org.eclipse.jdt.ui.Javadoc.backgroundColor") }

            fun wrappedHeader(content: String) =
                "<h5><div style='word-wrap: break-word; position: relative; margin-left: ${labelLeft}px; padding-top: ${labelTop}px;'>$content</div></h5>"

            fun img(src: URL) =
                "<img style='border:none; position: absolute; width: ${imageWidth}px; height: ${imageHeight}px; left: -${labelLeft + 1}px;' src='$src'/>"
        }

        private val expression = getReferenceExpression(element)

        private val descriptor = expression?.let {
            KotlinAnalysisFileCache.getAnalysisResult(element.containingKtFile).analysisResult.bindingContext[REFERENCE_TARGET, expression]
        } ?: (element as? KtDeclaration)?.resolveToDescriptor()

        override fun getHtml(): String? =
            descriptor?.header?.let { header ->
                val builder = StringBuilder()
                HTMLPrinter.insertPageProlog(builder, 0, fgRGB, bgRGB, javadocStyleSheet)
                builder.append(wrappedHeader(header))
                val content: String? = descriptor.findKDoc()?.let { KDocHtmlRenderer.render(it.contentTag, it.sections) }
                    ?: getSourceFileForElement(element, descriptor)?.findDeclarationForDescriptor(descriptor)?.docComment
                        ?.let { KDocHtmlRenderer.render(it.getDefaultSection(), it.getAllSections()) }
                    ?: element.getJavadocIfAvailable()?.let { "<p>$it</p>" }
                content?.let {
                    builder.append("<body><br>$it</body>")
                }
                HTMLPrinter.addPageEpilog(builder)
                builder.toString()
            }

        override fun getInputElement(): Any? = element

        override fun getInputName(): String = element.name.toString()

        private fun KtElement.getJavadocIfAvailable(): String? =
            (resolveToSourceDeclaration().firstOrNull() as? EclipseJavaSourceElement)?.elementBinding?.javaElement?.let {
                JavadocContentAccess2.getHTMLContent(it, true)
            }

        private fun getImage(value: DeclarationDescriptorWithVisibility) =
            JavaPlugin.getDefault().imagesOnFSRegistry.getImageURL(value.getImage())

        private fun KtFile.findDeclarationForDescriptor(descriptor: DeclarationDescriptor): KtDeclaration? {
            return findDeclarationInParsedFile(descriptor, this)
        }

        private val DeclarationDescriptor.header: String?
            get() = when (this) {
                is ValueDescriptor -> {
                    val receiver = if (isExtensionProperty) "${extensionReceiverParameter?.type?.render()}." else ""
                    header(this, "$receiver$name: ${type.render()}")
                }
                is FunctionDescriptor -> {
                    val receiver = if (isExtension) "${extensionReceiverParameter?.type?.render()}." else ""
                    val parameters = valueParameters.joinToString { "${it.name}: ${it.type.render()}" }
                    header(this, "fun $receiver$name: ($parameters) -> ${returnType?.render()}")
                }
                is ClassDescriptor -> header(this, "$kindString $name")
                else -> null
            }

        private fun DeclarationDescriptor.header(visible: DeclarationDescriptorWithVisibility, signature: String) =
            "${img(getImage(visible))} $annotationsHeader${escape("$signature ${definedIn()}")}"

        // Annotations of types belong to the compiler and only hide the types themselves
        private fun KotlinType.render() =
            DescriptorRenderer.SHORT_NAMES_IN_TYPES.withOptions { annotationFilter = { false } }.renderType(this)

        // Otherwise type arguments are taken for HTML tags and disappear
        private fun escape(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

        // As in the Java editor, annotations are shown line by line above the declaration
        private val DeclarationDescriptor.annotationsHeader: String
            get() {
                // Annotations of a property can belong to its field or getter
                val targets = listOfNotNull(
                    annotations,
                    (this as? PropertyDescriptor)?.backingField?.annotations,
                    (this as? PropertyDescriptor)?.getter?.annotations
                )

                return targets.flatMap { it }
                    .filter { it.fqName?.asString() != "kotlin.Metadata" }
                    .map { DescriptorRenderer.SHORT_NAMES_IN_TYPES.renderAnnotation(it) }
                    .distinct()
                    .joinToString("") { escape(it) + "<br>" }
            }

        private fun DeclarationDescriptorWithVisibility.getImage() =
            when {
                this is ValueDescriptor -> when (visibility.name) {
                    "local" -> JavaPluginImages.DESC_OBJS_LOCAL_VARIABLE
                    "private" -> JavaPluginImages.DESC_FIELD_PRIVATE
                    "public" -> JavaPluginImages.DESC_FIELD_PUBLIC
                    else -> JavaPluginImages.DESC_FIELD_DEFAULT
                }
                this is ClassDescriptor -> when (kind) {
                    INTERFACE -> JavaPluginImages.DESC_OBJS_INTERFACE
                    ENUM_CLASS, ENUM_ENTRY -> JavaPluginImages.DESC_OBJS_ENUM
                    else -> JavaPluginImages.DESC_OBJS_CLASS
                }
                else -> when (visibility.name) {
                    "local" -> JavaPluginImages.DESC_OBJS_LOCAL_VARIABLE
                    "private" -> JavaPluginImages.DESC_MISC_PRIVATE
                    "public" -> JavaPluginImages.DESC_MISC_PUBLIC
                    else -> JavaPluginImages.DESC_MISC_DEFAULT
                }
            }

        private fun DeclarationDescriptor.definedIn() = with(containingDeclaration) {
            "defined in " + when (this) {
                is FunctionDescriptor -> "fun $fqNameSafe"
                is PackageFragmentDescriptor -> "package ${fqName.asString().ifEmpty { "<root>" }}"
                is ClassDescriptor -> "$kindString $name"
                else -> this?.name
            }
        }

        private val ClassDescriptor.kindString: String
            get() = when (kind) {
                CLASS -> "class"
                INTERFACE -> "interface"
                ENUM_CLASS -> "enum class"
                ENUM_ENTRY -> "enum entry"
                ANNOTATION_CLASS -> "annotation class"
                OBJECT -> "object"
                else -> ""
            }
    }
}
