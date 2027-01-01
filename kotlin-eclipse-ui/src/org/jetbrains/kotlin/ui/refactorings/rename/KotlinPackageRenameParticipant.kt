package org.jetbrains.kotlin.ui.refactorings.rename

import org.eclipse.core.resources.IContainer
import org.eclipse.core.resources.IFile
import org.eclipse.core.resources.ResourcesPlugin
import org.eclipse.core.runtime.IProgressMonitor
import org.eclipse.jdt.core.ICompilationUnit
import org.eclipse.jdt.core.IJavaProject
import org.eclipse.jdt.core.IPackageFragment
import org.eclipse.jdt.core.IPackageFragmentRoot
import org.eclipse.jdt.core.JavaCore
import org.eclipse.ltk.core.refactoring.Change
import org.eclipse.ltk.core.refactoring.CompositeChange
import org.eclipse.ltk.core.refactoring.RefactoringStatus
import org.eclipse.ltk.core.refactoring.TextChange
import org.eclipse.ltk.core.refactoring.TextFileChange
import org.eclipse.ltk.core.refactoring.participants.CheckConditionsContext
import org.eclipse.ltk.core.refactoring.participants.RenameParticipant
import org.eclipse.text.edits.InsertEdit
import org.eclipse.text.edits.MultiTextEdit
import org.eclipse.text.edits.ReplaceEdit
import org.eclipse.text.edits.TextEdit
import org.jetbrains.kotlin.core.builder.KotlinPsiManager
import org.jetbrains.kotlin.core.utils.ProjectUtils
import org.jetbrains.kotlin.eclipse.ui.utils.EditorUtil
import org.jetbrains.kotlin.eclipse.ui.utils.getTextDocumentOffset
import org.jetbrains.kotlin.fileClasses.javaFileFacadeFqName
import org.jetbrains.kotlin.psi.KtDotQualifiedExpression
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtFile
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import org.jetbrains.kotlin.psi.KtUserType

/**
 * Renaming of a package moves its Kotlin files along with the Java ones, but only Java code is changed by JDT.
 * This changes package and import directives and qualified names which mean the moved declarations.
 */
class KotlinPackageRenameParticipant : RenameParticipant() {
    private lateinit var fragment: IPackageFragment

    override fun initialize(element: Any): Boolean {
        fragment = element as? IPackageFragment ?: return false
        return true
    }

    private val newName: String
        get() = arguments.newName

    override fun getName(): String = "Kotlin Package Rename Participant"

    override fun checkConditions(pm: IProgressMonitor?, context: CheckConditionsContext?): RefactoringStatus =
        RefactoringStatus()

    /** What is moved and what stays, everything is looked up before anything is changed. */
    private inner class Scope(val folder: IContainer) {
        val oldName: String = fragment.elementName
        private val projects = affectedProjects()
        val kotlinFiles = projects.flatMap { KotlinPsiManager.getFilesByProject(it.project) }.filter { it.exists() }
        val javaUnits = projects.flatMap { javaUnits(it) }

        val movedKotlin = kotlinFiles.filter { it.parent == folder }.toSet()
        val remainingKotlin = kotlinFiles.filter {
            it !in movedKotlin && KotlinPsiManager.getParsedFile(it).packageFqName.asString() == oldName
        }
        val remainingJava = javaUnits.filter { it.parent.elementName == oldName && it.resource.parent != folder }

        val movedKotlinNames = movedKotlin.flatMapTo(hashSetOf()) { declaredNames(KotlinPsiManager.getParsedFile(it)) }
        val movedJavaNames = javaUnits.filter { it.resource.parent == folder }
            .mapTo(hashSetOf()) { it.elementName.substringBeforeLast('.') }
        val movedNames = movedKotlinNames + movedJavaNames
        val remainingNames = remainingKotlin.flatMapTo(hashSetOf()) { declaredNames(KotlinPsiManager.getParsedFile(it)) } +
                remainingJava.map { it.elementName.substringBeforeLast('.') }
        val packageRemains = remainingKotlin.isNotEmpty() || remainingJava.isNotEmpty()
    }

    private val scope: Scope? by lazy {
        (fragment.resource as? IContainer)?.takeIf { arguments.updateReferences }?.let { Scope(it) }
    }

    // Kotlin files are changed before they are moved. LTK asks for this change before the other one
    override fun createPreChange(pm: IProgressMonitor?): Change? = scope?.run {
        val changes = arrayListOf<Change>()
        for (file in kotlinFiles) {
            val ktFile = KotlinPsiManager.getParsedFile(file)
            if (!ktFile.text.contains(oldName) && file !in movedKotlin && ktFile.packageFqName.asString() != oldName) continue

            val edits = editsOfKotlinFile(
                file, ktFile, oldName, file in movedKotlin, movedNames, remainingNames, packageRemains
            )
            if (edits.isNotEmpty()) changes.add(textChange(file, edits))
        }

        if (changes.isEmpty()) null else CompositeChange("Changes in Kotlin", changes.toTypedArray<Change>())
    }

    // Changes of Java files are added to the ones of JDT, which are known here
    override fun createChange(pm: IProgressMonitor?): Change? = scope?.run {
        val javaChanges = arrayListOf<Change>()
        for (unit in javaUnits) {
            val file = unit.resource as? IFile ?: continue
            val existing: TextChange? = getTextChange(unit) ?: getTextChange(file)
            existing?.edit?.let { fixImportsOfJdt(it, oldName, movedKotlinNames) }
            if (file.parent == folder) continue

            val edits = editsOfJavaFile(file, unit, oldName, movedKotlinNames)
            if (edits.isEmpty()) continue

            if (existing != null) {
                edits.forEach { existing.addEdit(it) }
            } else {
                javaChanges.add(textChange(file, edits))
            }
        }

        if (javaChanges.isEmpty()) null
        else CompositeChange("Changes of Kotlin names in Java", javaChanges.toTypedArray<Change>())
    }

    // JDT takes Kotlin classes for ones which stay in the old package and imports them from there
    private fun fixImportsOfJdt(edit: TextEdit, oldName: String, movedKotlinNames: Set<String>) {
        edit.children.forEach { fixImportsOfJdt(it, oldName, movedKotlinNames) }

        val text = when (edit) {
            is InsertEdit -> edit.text
            is ReplaceEdit -> edit.text
            else -> return
        }
        val fixed = movedKotlinNames.fold(text) { result, name ->
            result.replace(Regex("(?<![\\w.])${Regex.escape("$oldName.$name")}(?![\\w])"), "$newName.$name")
        }
        val parent = edit.parent ?: return
        if (fixed == text) return

        val replacement =
            if (edit is ReplaceEdit) ReplaceEdit(edit.offset, edit.length, fixed) else InsertEdit(edit.offset, fixed)
        val index = parent.children.indexOf(edit)
        parent.removeChild(index)
        parent.addChild(replacement)
    }

    private fun textChange(file: IFile, edits: List<TextEdit>) = TextFileChange(file.name, file).apply {
        edit = MultiTextEdit().also { multi -> edits.forEach(multi::addChild) }
    }

    // The project of the package and the projects depending on it
    private fun affectedProjects(): List<IJavaProject> {
        val own = fragment.javaProject.project

        return ResourcesPlugin.getWorkspace().root.projects
            .filter { it.isAccessible && it.hasNature(JavaCore.NATURE_ID) }
            .filter { it == own || own in ProjectUtils.getDependencyProjects(JavaCore.create(it)) }
            .map { JavaCore.create(it) }
    }

    private fun javaUnits(project: IJavaProject): List<ICompilationUnit> =
        project.packageFragmentRoots
            .filter { it.kind == IPackageFragmentRoot.K_SOURCE }
            .flatMap { root -> root.children.filterIsInstance<IPackageFragment>() }
            .flatMap { it.compilationUnits.asList() }

    private fun declaredNames(file: KtFile): List<String> =
        file.declarations.filterIsInstance<KtNamedDeclaration>().mapNotNull { it.name } +
                // The class Java sees top level functions and properties in
                file.javaFileFacadeFqName.shortName().asString()

    private fun editsOfKotlinFile(
        file: IFile,
        ktFile: KtFile,
        oldName: String,
        isMoved: Boolean,
        movedNames: Set<String>,
        remainingNames: Set<String>,
        packageRemains: Boolean
    ): List<TextEdit> {
        val document = EditorUtil.getDocument(file)
        val edits = arrayListOf<TextEdit>()
        fun replace(element: KtElement, text: String) {
            edits.add(ReplaceEdit(element.getTextDocumentOffset(document), element.textLength, text))
        }

        val imports = ktFile.importDirectives
        val newImports = linkedSetOf<String>()
        val simpleNames = hashSetOf<String>()

        ktFile.importList?.accept(object : KtTreeVisitorVoid() {
            override fun visitDotQualifiedExpression(expression: KtDotQualifiedExpression) {
                super.visitDotQualifiedExpression(expression)
                val selector = expression.selectorExpression as? KtSimpleNameExpression ?: return
                if (expression.receiverExpression.text == oldName && selector.getReferencedName() in movedNames) {
                    replace(expression.receiverExpression, newName)
                }
            }
        })

        ktFile.accept(object : KtTreeVisitorVoid() {
            override fun visitImportList(importList: org.jetbrains.kotlin.psi.KtImportList) {}

            override fun visitPackageDirective(directive: org.jetbrains.kotlin.psi.KtPackageDirective) {}

            override fun visitDotQualifiedExpression(expression: KtDotQualifiedExpression) {
                super.visitDotQualifiedExpression(expression)
                val selector = expression.selectorExpression?.let {
                    it as? KtSimpleNameExpression
                        ?: (it as? org.jetbrains.kotlin.psi.KtCallExpression)?.calleeExpression as? KtSimpleNameExpression
                } ?: return
                if (expression.receiverExpression.text == oldName && selector.getReferencedName() in movedNames) {
                    replace(expression.receiverExpression, newName)
                }
            }

            override fun visitUserType(type: KtUserType) {
                super.visitUserType(type)
                val qualifier = type.qualifier
                if (qualifier == null) {
                    type.referencedName?.let(simpleNames::add)
                } else if (qualifier.text == oldName && type.referencedName in movedNames) {
                    replace(qualifier, newName)
                }
            }

            override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
                super.visitSimpleNameExpression(expression)
                val parent = expression.parent
                if (parent !is KtDotQualifiedExpression || parent.receiverExpression == expression) {
                    simpleNames.add(expression.getReferencedName())
                }
            }
        })

        val imported = imports.mapNotNullTo(hashSetOf()) { it.aliasName ?: it.importedFqName?.shortName()?.asString() }
        val isInOldPackage = ktFile.packageFqName.asString() == oldName

        for (directive in imports) {
            if (!directive.isAllUnder || directive.importedFqName?.asString() != oldName) continue
            if (packageRemains) {
                newImports.add("$newName.*")
            } else {
                directive.importedReference?.let { replace(it, newName) }
            }
        }

        // Declarations of the same package are seen without imports, which stops when one of the sides moves
        if (isMoved) {
            ktFile.packageDirective?.packageNameExpression?.let { replace(it, newName) }
            (simpleNames - imported).filter { it in remainingNames }.forEach { newImports.add("$oldName.$it") }
        } else if (isInOldPackage) {
            (simpleNames - imported).filter { it in movedNames }.forEach { newImports.add("$newName.$it") }
        }

        if (newImports.isNotEmpty()) {
            val delimiter = org.eclipse.jface.text.TextUtilities.getDefaultLineDelimiter(document)
            val last: KtElement? = imports.lastOrNull() ?: ktFile.packageDirective
            val offset = last?.let { it.getTextDocumentOffset(document) + it.textLength } ?: 0
            val text = newImports.joinToString("") { "${delimiter}import $it" }
            edits.add(InsertEdit(offset, text))
        }

        return edits
    }

    // JDT knows nothing about names of Kotlin declarations in the moved package
    private fun editsOfJavaFile(
        file: IFile,
        unit: ICompilationUnit,
        oldName: String,
        movedKotlinNames: Set<String>
    ): List<TextEdit> {
        if (movedKotlinNames.isEmpty()) return emptyList()

        val source = unit.source ?: return emptyList()
        val names = movedKotlinNames.joinToString("|") { Regex.escape(it) }
        val edits = arrayListOf<TextEdit>()

        Regex("(?<![\\w.])${Regex.escape(oldName)}(?=\\.(?:$names)(?![\\w]))").findAll(source)
            .forEach { edits.add(ReplaceEdit(it.range.first, oldName.length, newName)) }

        // Classes of the same package, which were used without imports
        if (unit.parent.elementName == oldName) {
            val used = movedKotlinNames.filter {
                Regex("(?<![\\w.\"])${Regex.escape(it)}(?![\\w\"])").containsMatchIn(source)
            }
            val declaration = unit.getPackageDeclaration(oldName)
            if (used.isNotEmpty() && declaration.exists()) {
                val delimiter = org.eclipse.jface.text.TextUtilities.getDefaultLineDelimiter(EditorUtil.getDocument(file))
                val range = declaration.sourceRange
                val text = used.joinToString("") { "${delimiter}import $newName.$it;" }
                edits.add(InsertEdit(range.offset + range.length, delimiter + text))
            }
        }

        return edits
    }
}
