package org.jetbrains.kotlin.ui.refactorings.rename

import org.eclipse.core.resources.IFile
import org.eclipse.core.runtime.IProgressMonitor
import org.eclipse.core.runtime.NullProgressMonitor
import org.eclipse.jdt.core.search.IJavaSearchConstants
import org.eclipse.jdt.core.search.SearchEngine
import org.eclipse.jdt.core.search.SearchMatch
import org.eclipse.jdt.core.search.SearchPattern
import org.eclipse.jdt.core.search.SearchRequestor
import org.eclipse.ltk.core.refactoring.Change
import org.eclipse.ltk.core.refactoring.CompositeChange
import org.eclipse.ltk.core.refactoring.RefactoringStatus
import org.eclipse.ltk.core.refactoring.TextFileChange
import org.eclipse.ltk.core.refactoring.participants.CheckConditionsContext
import org.eclipse.ltk.core.refactoring.participants.RefactoringParticipant
import org.eclipse.ltk.core.refactoring.participants.RenameProcessor
import org.eclipse.ltk.core.refactoring.participants.SharableParticipants
import org.eclipse.ltk.core.refactoring.resource.RenameResourceChange
import org.eclipse.text.edits.MultiTextEdit
import org.eclipse.text.edits.ReplaceEdit
import org.jetbrains.kotlin.core.builder.KotlinPsiManager
import org.jetbrains.kotlin.core.model.KotlinAnalysisFileCache
import org.jetbrains.kotlin.descriptors.ConstructorDescriptor
import org.jetbrains.kotlin.eclipse.ui.utils.EditorUtil
import org.jetbrains.kotlin.eclipse.ui.utils.getTextDocumentOffset
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils

/**
 * Renames a class written in Kotlin, and its file if they are named alike. The refactoring of Java can't do it:
 * it wants a Java compilation unit of the class.
 */
internal class KotlinClassRenameProcessor(
    private val declaration: KtClassOrObject,
    private val newName: String
) : RenameProcessor() {
    private val oldName = declaration.name!!

    override fun isApplicable(): Boolean = true

    override fun getElements(): Array<Any> = arrayOf(declaration)

    override fun getIdentifier(): String = "org.jetbrains.kotlin.ui.refactoring.renameClassProcessor"

    override fun getProcessorName(): String = "Rename class"

    override fun checkInitialConditions(pm: IProgressMonitor?): RefactoringStatus = RefactoringStatus()

    override fun checkFinalConditions(pm: IProgressMonitor?, context: CheckConditionsContext?): RefactoringStatus {
        val file = KotlinPsiManager.getEclipseFile(declaration.containingKtFile)

        return if (file != null && isNamedAsClass(file) && file.parent.findMember("$newName.kt") != null) {
            RefactoringStatus.createFatalErrorStatus("File $newName.kt already exists")
        } else {
            RefactoringStatus()
        }
    }

    override fun loadParticipants(
        status: RefactoringStatus?,
        sharedParticipants: SharableParticipants?
    ): Array<RefactoringParticipant> = emptyArray()

    override fun createChange(pm: IProgressMonitor?): Change {
        val edits = linkedMapOf<IFile, MutableMap<Int, ReplaceEdit>>()
        fun replace(file: IFile, offset: Int, length: Int) {
            edits.getOrPut(file) { linkedMapOf() }[offset] = ReplaceEdit(offset, length, newName)
        }

        val declarationFile = KotlinPsiManager.getEclipseFile(declaration.containingKtFile)
        val identifier = declaration.nameIdentifier
        if (declarationFile != null && identifier != null) {
            val offset = declaration.getTextDocumentOffset(EditorUtil.getDocument(declarationFile))
            replace(declarationFile, offset, identifier.textLength)
        }

        addKotlinReferences(::replace)
        addJavaReferences(::replace)

        val changes = edits.map<IFile, MutableMap<Int, ReplaceEdit>, Change> { (file, fileEdits) ->
            TextFileChange(file.name, file).apply {
                edit = MultiTextEdit().also { multi -> fileEdits.values.forEach(multi::addChild) }
            }
        }.toMutableList()
        // The file is renamed after its text is changed
        if (declarationFile != null && isNamedAsClass(declarationFile)) {
            changes.add(RenameResourceChange(declarationFile.fullPath, "$newName.kt"))
        }

        return CompositeChange("Rename $oldName to $newName", changes.toTypedArray())
    }

    private fun isNamedAsClass(file: IFile) = declaration.parent == declaration.containingKtFile &&
            file.fullPath.removeFileExtension().lastSegment() == oldName

    private fun key(element: KtElement): String =
        "${element.containingKtFile.virtualFilePath}:${element.textOffset}"

    private fun addKotlinReferences(replace: (IFile, Int, Int) -> Unit) {
        val files = projectsSeeing(declaration)
            .flatMap { KotlinPsiManager.getFilesByProject(it.project) }
            .filter { it.exists() && KotlinPsiManager.getParsedFile(it).text.contains(oldName) }

        for (file in files) {
            val ktFile = KotlinPsiManager.getParsedFile(file)
            val references = arrayListOf<KtSimpleNameExpression>()
            ktFile.accept(object : KtTreeVisitorVoid() {
                override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
                    super.visitSimpleNameExpression(expression)
                    if (expression.getReferencedName() == oldName) references.add(expression)
                }
            })
            if (references.isEmpty()) continue

            val context = KotlinAnalysisFileCache.getAnalysisResult(ktFile).analysisResult.bindingContext
            for (reference in references) {
                val target = context[BindingContext.REFERENCE_TARGET, reference] ?: continue
                // A call of a constructor means the class too
                val targetClass = if (target is ConstructorDescriptor) target.constructedClass else target
                val source = DescriptorToSourceUtils.descriptorToDeclaration(targetClass) as? KtElement ?: continue
                if (key(source) != key(declaration)) continue

                replace(file, reference.getTextDocumentOffset(EditorUtil.getDocument(file)), reference.textLength)
            }
        }
    }

    private fun addJavaReferences(replace: (IFile, Int, Int) -> Unit) {
        val type = declaration.fqName?.asString()
            ?.let { KotlinPsiManager.getJavaProject(declaration)?.findType(it) } ?: return
        val pattern = SearchPattern.createPattern(type, IJavaSearchConstants.REFERENCES) ?: return
        val name = Regex("(?<![\\w$])${Regex.escape(oldName)}(?![\\w$])")

        val requestor = object : SearchRequestor() {
            override fun acceptSearchMatch(match: SearchMatch) {
                val file = match.resource as? IFile ?: return
                if (file.fileExtension != "java") return

                val text = EditorUtil.getDocument(file).get(match.offset, match.length)
                name.findAll(text).forEach { replace(file, match.offset + it.range.first, oldName.length) }
            }
        }
        SearchEngine().search(
            pattern, arrayOf(SearchEngine.getDefaultSearchParticipant()),
            SearchEngine.createWorkspaceScope(), requestor, NullProgressMonitor()
        )
    }
}
