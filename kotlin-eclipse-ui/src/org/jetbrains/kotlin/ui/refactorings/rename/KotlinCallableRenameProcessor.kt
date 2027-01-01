package org.jetbrains.kotlin.ui.refactorings.rename

import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameUnsafe
import org.jetbrains.kotlin.builtins.jvm.JavaToKotlinClassMap
import org.eclipse.jdt.core.Signature
import org.jetbrains.kotlin.psi.KtNamedFunction
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.incremental.components.NoLookupLocation
import org.jetbrains.kotlin.descriptors.FunctionDescriptor
import org.eclipse.jdt.core.IType
import org.eclipse.jdt.core.IMethod
import org.eclipse.jdt.core.IMember
import org.eclipse.core.resources.IFile
import org.eclipse.core.resources.ResourcesPlugin
import org.eclipse.core.runtime.IProgressMonitor
import org.eclipse.core.runtime.NullProgressMonitor
import org.eclipse.jdt.core.IJavaProject
import org.eclipse.jdt.core.JavaCore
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
import org.eclipse.text.edits.MultiTextEdit
import org.eclipse.text.edits.ReplaceEdit
import org.jetbrains.kotlin.core.builder.KotlinPsiManager
import org.jetbrains.kotlin.core.model.KotlinAnalysisFileCache
import org.jetbrains.kotlin.core.utils.ProjectUtils
import org.jetbrains.kotlin.descriptors.CallableMemberDescriptor
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.ValueParameterDescriptor
import org.jetbrains.kotlin.eclipse.ui.utils.EditorUtil
import org.jetbrains.kotlin.eclipse.ui.utils.getTextDocumentOffset
import org.jetbrains.kotlin.fileClasses.javaFileFacadeFqName
import org.jetbrains.kotlin.lexer.KtTokens
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtElement
import org.jetbrains.kotlin.psi.KtNamedDeclaration
import org.jetbrains.kotlin.psi.KtObjectDeclaration
import org.jetbrains.kotlin.psi.KtParameter
import org.jetbrains.kotlin.psi.KtProperty
import org.jetbrains.kotlin.psi.KtSimpleNameExpression
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import org.jetbrains.kotlin.psi.psiUtil.containingClassOrObject
import org.jetbrains.kotlin.resolve.BindingContext
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils

/** A property of a class or a file, including one declared by a parameter of a constructor. */
private fun isProperty(element: KtElement): Boolean =
    (element is KtProperty && !element.isLocal) || (element is KtParameter && element.hasValOrVar())

/** Whether the element is a property or a function which [KotlinCallableRenameProcessor] renames. */
internal fun isRenamedAsCallable(element: KtElement): Boolean =
    isProperty(element) || (element is KtNamedFunction && !element.isLocal)

/**
 * Renames a property or a function in the whole workspace, with everything it overrides or is overridden by.
 * The refactoring of Java can't do it: here Kotlin references are found by resolving them, and Java code is
 * changed where it calls or overrides the methods made of the declarations.
 */
internal class KotlinCallableRenameProcessor(
    private val declaration: KtNamedDeclaration,
    private val newName: String
) : RenameProcessor() {
    private val oldName = declaration.name!!
    private val isFunction = declaration is KtNamedFunction

    override fun isApplicable(): Boolean = true

    override fun getElements(): Array<Any> = arrayOf(declaration)

    override fun getIdentifier(): String = "org.jetbrains.kotlin.ui.refactoring.renameCallableProcessor"

    override fun getProcessorName(): String = if (isFunction) "Rename function" else "Rename property"

    override fun checkInitialConditions(pm: IProgressMonitor?): RefactoringStatus = RefactoringStatus()

    override fun checkFinalConditions(pm: IProgressMonitor?, context: CheckConditionsContext?): RefactoringStatus {
        // A method of a library or of Java code keeps its name, so the overriding one has to keep it too
        return if (overridesForeignMethod(descriptorOf(declaration))) {
            RefactoringStatus.createFatalErrorStatus(
                "$oldName overrides a declaration which is not written in Kotlin, it can't be renamed here"
            )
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
        fun replace(file: IFile, offset: Int, length: Int, text: String) {
            edits.getOrPut(file) { linkedMapOf() }[offset] = ReplaceEdit(offset, length, text)
        }

        val projects = projectsSeeing(declaration)
        val files = projects
            .flatMap { KotlinPsiManager.getFilesByProject(it.project) }
            .filter { it.exists() && KotlinPsiManager.getParsedFile(it).text.contains(oldName) }

        val candidates = arrayListOf<Set<String>>()
        val named = arrayListOf<Pair<KtNamedDeclaration, Set<String>>>()
        val references = arrayListOf<Pair<IFile, KtSimpleNameExpression>>()

        for (file in files) {
            KotlinPsiManager.getParsedFile(file).accept(object : KtTreeVisitorVoid() {
                override fun visitNamedDeclaration(found: KtNamedDeclaration) {
                    super.visitNamedDeclaration(found)
                    if (found.name == oldName && isRenamedAsCallable(found) && (found is KtNamedFunction) == isFunction) {
                        named.add(found to roots(descriptorOf(found)))
                    }
                }

                // A class can join declarations: one it inherits from a class implements one of an interface
                override fun visitClassOrObject(classOrObject: KtClassOrObject) {
                    super.visitClassOrObject(classOrObject)
                    val scope = (descriptorOf(classOrObject) as? ClassDescriptor)?.unsubstitutedMemberScope ?: return
                    val name = Name.identifier(oldName)
                    val members: Collection<CallableMemberDescriptor> =
                        if (isFunction) scope.getContributedFunctions(name, NoLookupLocation.FROM_IDE)
                        else scope.getContributedVariables(name, NoLookupLocation.FROM_IDE)
                    members.filter { !it.kind.isReal }.mapTo(candidates, ::roots)
                }

                override fun visitSimpleNameExpression(expression: KtSimpleNameExpression) {
                    super.visitSimpleNameExpression(expression)
                    if (expression.getReferencedName() == oldName) references.add(file to expression)
                }
            })
        }

        // Everything sharing a declaration at the top with the renamed one is renamed together with it
        val keys = hashSetOf(key(declaration))
        keys.addAll(roots(descriptorOf(declaration)))
        val groups = candidates + named.map { (found, roots) -> roots + key(found) }
        do {
            var added = false
            for (group in groups) {
                if (group.any { it in keys }) added = keys.addAll(group) || added
            }
        } while (added)

        val declarations = named.map { it.first }.filter { key(it) in keys }.toMutableList()
        if (declaration !in declarations) declarations.add(declaration)

        for (renamed in declarations) {
            val file = KotlinPsiManager.getEclipseFile(renamed.containingKtFile) ?: continue
            val identifier = renamed.nameIdentifier ?: continue
            replace(
                file, renamed.getTextDocumentOffset(EditorUtil.getDocument(file)), identifier.textLength, newName
            )
        }

        for ((file, reference) in references) {
            val context = KotlinAnalysisFileCache.getAnalysisResult(reference.containingKtFile)
                .analysisResult.bindingContext
            // An import of an overloaded function means several declarations
            val targets = context[BindingContext.REFERENCE_TARGET, reference]?.let(::listOf)
                ?: context[BindingContext.AMBIGUOUS_REFERENCE_TARGET, reference]
                ?: continue
            if (targets.none { target -> targetsOf(target).any { it in keys } }) continue

            replace(file, reference.getTextDocumentOffset(EditorUtil.getDocument(file)), reference.textLength, newName)
        }

        declarations.forEach { addJavaChanges(it, ::replace) }

        val changes = edits.map { (file, fileEdits) ->
            TextFileChange(file.name, file).apply {
                edit = MultiTextEdit().also { multi -> fileEdits.values.forEach(multi::addChild) }
            }
        }

        return CompositeChange("Rename $oldName to $newName", changes.toTypedArray<Change>())
    }

    private fun descriptorOf(element: KtNamedDeclaration): DeclarationDescriptor? {
        val context = KotlinAnalysisFileCache.getAnalysisResult(element.containingKtFile).analysisResult.bindingContext

        return if (element is KtParameter) {
            context[BindingContext.PRIMARY_CONSTRUCTOR_PARAMETER, element]
        } else {
            context[BindingContext.DECLARATION_TO_DESCRIPTOR, element]
        }
    }

    private fun key(element: KtElement): String =
        "${element.containingKtFile.virtualFilePath}:${element.textOffset}"

    // The declarations at the top of the overriding chain
    private fun roots(descriptor: DeclarationDescriptor?): Set<String> {
        val member = descriptor as? CallableMemberDescriptor ?: return emptySet()
        if (member.overriddenDescriptors.isEmpty()) {
            val source = DescriptorToSourceUtils.descriptorToDeclaration(member.original) as? KtElement
            return setOfNotNull(source?.let(::key))
        }

        return member.overriddenDescriptors.flatMapTo(hashSetOf(), ::roots)
    }

    private fun overridesForeignMethod(descriptor: DeclarationDescriptor?): Boolean {
        val member = descriptor as? CallableMemberDescriptor ?: return false

        return member.overriddenDescriptors.any {
            (it.kind.isReal && DescriptorToSourceUtils.descriptorToDeclaration(it.original) !is KtElement) ||
                    overridesForeignMethod(it)
        }
    }

    private fun targetsOf(target: DeclarationDescriptor): Set<String> {
        val source = (DescriptorToSourceUtils.descriptorToDeclaration(target.original) as? KtElement)?.let(::key)

        return when {
            target is CallableMemberDescriptor && (target is FunctionDescriptor) == isFunction ->
                roots(target) + listOfNotNull(source)

            isFunction || target !is ValueParameterDescriptor -> emptySet()
            // Parameters of copy() of a data class stand for its properties
            target.containingDeclaration.name.asString() == "copy" -> {
                val dataClass = target.containingDeclaration.containingDeclaration as? ClassDescriptor
                val psi = dataClass?.let(DescriptorToSourceUtils::descriptorToDeclaration) as? KtClassOrObject
                setOfNotNull(psi?.primaryConstructorParameters?.find { it.name == oldName }?.let(::key))
            }

            else -> setOfNotNull(source)
        }
    }

    // Java code sees a function as a method, and a property as a getter, a setter or a field
    private fun addJavaChanges(renamed: KtNamedDeclaration, replace: (IFile, Int, Int, String) -> Unit) {
        if (renamed.hasModifier(KtTokens.PRIVATE_KEYWORD)) return

        val javaProject = KotlinPsiManager.getJavaProject(renamed) ?: return
        val owner = renamed.containingClassOrObject
        val owners = if (owner == null) {
            listOf(renamed.containingKtFile.javaFileFacadeFqName.asString())
        } else {
            // Fields of a companion object are kept by the class around it
            listOfNotNull(
                owner.fqName?.asString(),
                (owner as? KtObjectDeclaration)?.takeIf { it.isCompanion() }
                    ?.containingClassOrObject?.fqName?.asString()
            )
        }

        val names = if (isFunction) {
            mapOf(oldName to newName)
        } else {
            mapOf(
                oldName to newName,
                getterName(oldName) to getterName(newName),
                setterName(oldName) to setterName(newName)
            )
        }
        val function = descriptorOf(renamed) as? FunctionDescriptor
        // The types the method has in Java: an extension takes its receiver first, a suspend function a continuation
        val parameterTypes = function?.let {
            listOfNotNull(it.extensionReceiverParameter?.type) + it.valueParameters.map { parameter -> parameter.type } +
                    if (it.isSuspend) listOf(null) else emptyList<KotlinType?>()
        }

        for (type in owners.mapNotNull { javaProject.findType(it) }) {
            val members: List<IMember> = if (isFunction) {
                // Overloads differ only by types of their parameters
                type.methods.filter { it.elementName == oldName && hasParameters(it, parameterTypes.orEmpty()) }
            } else {
                type.methods.filter { it.elementName != oldName && it.elementName in names } +
                        type.fields.filter { it.elementName == oldName } +
                        type.methods.filter { it.elementName == oldName && isBooleanStyle(oldName) }
            }

            val methods = members.filterIsInstance<IMethod>()
            val overriding = if (methods.isEmpty()) emptyList() else javaOverrides(type, methods, replace, names)

            for (member in members + overriding) {
                addJavaReferences(member, names.getValue(member.elementName), replace)
            }
        }
    }

    // Methods of Java classes which override the renamed ones are renamed, their declarations included
    private fun javaOverrides(
        type: IType,
        methods: List<IMethod>,
        replace: (IFile, Int, Int, String) -> Unit,
        names: Map<String, String>
    ): List<IMethod> {
        val subtypes = type.newTypeHierarchy(NullProgressMonitor()).getAllSubtypes(type)
        val overriding = subtypes
            .filter { it.resource?.fileExtension == "java" }
            .flatMap { subtype -> methods.flatMap { subtype.findMethods(it)?.asList().orEmpty() } }

        for (method in overriding) {
            val file = method.resource as? IFile ?: continue
            val range = method.nameRange
            replace(file, range.offset, range.length, names.getValue(method.elementName))
        }

        return overriding
    }

    private fun hasParameters(method: IMethod, types: List<KotlinType?>): Boolean =
        method.numberOfParameters == types.size && method.parameterTypes.zip(types).all { (signature, type) ->
            val javaName = Signature.getSignatureSimpleName(Signature.getTypeErasure(signature))
            val classifier = type?.constructor?.declarationDescriptor as? ClassDescriptor
            // Arrays and type parameters are not told apart
            if (classifier == null || javaName.endsWith("[]") || javaName.length == 1) return@all true

            val kotlinName = classifier.name.asString()
            javaName.substringAfterLast('.') == JavaToKotlinClassMap.mapKotlinToJava(classifier.fqNameUnsafe)
                ?.shortClassName?.asString().orEmpty().ifEmpty { kotlinName } ||
                    // Primitive types of Java
                    javaName == kotlinName.lowercase()
        }

    private fun addJavaReferences(member: IMember, replacement: String, replace: (IFile, Int, Int, String) -> Unit) {
        val pattern = SearchPattern.createPattern(member, IJavaSearchConstants.REFERENCES) ?: return
        val name = Regex("(?<![\\w$])${Regex.escape(member.elementName)}(?![\\w$])")
        val requestor = object : SearchRequestor() {
            override fun acceptSearchMatch(match: SearchMatch) {
                val file = match.resource as? IFile ?: return
                if (file.fileExtension != "java") return

                val text = EditorUtil.getDocument(file).get(match.offset, match.length)
                // The match is a call with its arguments, the name of the method goes first
                val found = name.find(text) ?: return
                replace(file, match.offset + found.range.first, member.elementName.length, replacement)
            }
        }
        SearchEngine().search(
            pattern, arrayOf(SearchEngine.getDefaultSearchParticipant()),
            SearchEngine.createWorkspaceScope(), requestor, NullProgressMonitor()
        )
    }

    private fun isBooleanStyle(name: String) = name.length > 2 && name.startsWith("is") && !name[2].isLowerCase()

    private fun getterName(name: String) =
        if (isBooleanStyle(name)) name else "get" + name.replaceFirstChar(Char::uppercaseChar)

    private fun setterName(name: String) =
        "set" + if (isBooleanStyle(name)) name.substring(2) else name.replaceFirstChar(Char::uppercaseChar)
}

/** The project of the declaration and the ones depending on it. */
internal fun projectsSeeing(declaration: KtElement): List<IJavaProject> {
    val own = KotlinPsiManager.getJavaProject(declaration)?.project ?: return emptyList()

    return ResourcesPlugin.getWorkspace().root.projects
        .filter { it.isAccessible && it.hasNature(JavaCore.NATURE_ID) }
        .filter { it == own || own in ProjectUtils.getDependencyProjects(JavaCore.create(it)) }
        .map { JavaCore.create(it) }
}
