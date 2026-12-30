package org.jetbrains.kotlin.ui.editors

import org.eclipse.core.resources.IProject
import org.eclipse.core.resources.ResourcesPlugin
import org.eclipse.core.runtime.IProgressMonitor
import org.eclipse.core.runtime.OperationCanceledException
import org.eclipse.jdt.core.IJavaProject
import org.eclipse.jdt.core.IMethod
import org.eclipse.jdt.core.IType
import org.eclipse.jdt.core.JavaCore
import org.jetbrains.kotlin.core.builder.KotlinPsiManager
import org.jetbrains.kotlin.core.log.KotlinLogger
import org.jetbrains.kotlin.core.model.toLightElements
import org.jetbrains.kotlin.core.utils.ProjectUtils
import org.jetbrains.kotlin.descriptors.CallableMemberDescriptor
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.FunctionDescriptor
import org.jetbrains.kotlin.descriptors.Modality
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.incremental.components.NoLookupLocation
import org.jetbrains.kotlin.psi.KtClassOrObject
import org.jetbrains.kotlin.psi.KtDeclaration
import org.jetbrains.kotlin.psi.KtTreeVisitorVoid
import org.jetbrains.kotlin.psi.KtUserType
import org.jetbrains.kotlin.resolve.DescriptorToSourceUtils
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.resolve.descriptorUtil.overriddenTreeUniqueAsSequence
import org.jetbrains.kotlin.types.KotlinType
import org.jetbrains.kotlin.ui.editors.quickassist.resolveToDescriptor

/**
 * A subtype of the class whose implementations are searched.
 *
 * @property supertypes names of its direct supertypes
 * @property member the method declared by the type, if implementations of a method are searched
 */
internal data class Subtype(
    val type: IType,
    val supertypes: List<String>,
    val member: IMethod? = null,
    val isMemberAbstract: Boolean = false
) {
    val name: String
        get() = type.getFullyQualifiedName('.')
}

/**
 * Finds subtypes written in Kotlin by reading the sources. The Java search knows them only from its index of
 * the light classes, which can be incomplete, and then it silently finds nothing.
 */
internal fun findKotlinSubtypes(
    descriptor: DeclarationDescriptor,
    javaProject: IJavaProject,
    monitor: IProgressMonitor
): List<Subtype> {
    val member = descriptor as? CallableMemberDescriptor
    val baseClass = (member?.containingDeclaration ?: descriptor) as? ClassDescriptor ?: return emptyList()

    return findSubclasses(baseClass, javaProject.project, monitor).mapNotNull { (_, subclass, project) ->
        val type = project.findType(subclass.fqNameSafe.asString()) ?: return@mapNotNull null
        val supertypes = subclass.typeConstructor.supertypes
            .mapNotNull { it.constructor.declarationDescriptor?.fqNameSafe?.asString() }
        val declared = member?.let { findDeclaredMember(it, subclass) }

        Subtype(
            type, supertypes,
            declared?.let { findJavaMethod(it, type) },
            declared?.modality == Modality.ABSTRACT
        )
    }
}

private data class Subclass(val declaration: KtClassOrObject, val descriptor: ClassDescriptor, val project: IJavaProject)

private fun findSubclasses(baseClass: ClassDescriptor, project: IProject, monitor: IProgressMonitor): List<Subclass> {
    // Subclasses can be only in the project itself and in projects depending on it
    val projects = ResourcesPlugin.getWorkspace().root.projects
        .filter { it.isAccessible && it.hasNature(JavaCore.NATURE_ID) }
        .map { JavaCore.create(it) }
        .filter { it.project == project || project in ProjectUtils.getDependencyProjects(it) }

    val classes = projects.flatMap { javaProject ->
        KotlinPsiManager.getFilesByProject(javaProject.project).filter { it.exists() }.flatMap { file ->
            val result = arrayListOf<Pair<KtClassOrObject, IJavaProject>>()
            KotlinPsiManager.getParsedFile(file).accept(object : KtTreeVisitorVoid() {
                override fun visitClassOrObject(classOrObject: KtClassOrObject) {
                    super.visitClassOrObject(classOrObject)
                    if (classOrObject.fqName != null) result.add(classOrObject to javaProject)
                }
            })
            result
        }
    }

    // Only classes naming a found one among their supertypes are resolved, subclasses of subclasses included
    val found = linkedMapOf<String, Subclass>()
    val baseName = baseClass.fqNameSafe.asString()
    val names = hashSetOf(baseClass.name.asString())
    do {
        var added = false
        for ((declaration, javaProject) in classes) {
            if (monitor.isCanceled) throw OperationCanceledException()

            val fqName = declaration.fqName?.asString() ?: continue
            if (fqName in found || declaration.superTypeNames().none { it in names }) continue

            val descriptor = try {
                declaration.resolveToDescriptor() as? ClassDescriptor
            } catch (e: RuntimeException) {
                KotlinLogger.logError("Could not resolve $fqName", e)
                null
            } ?: continue

            if (!descriptor.defaultType.inheritsFrom(baseName)) continue

            found[fqName] = Subclass(declaration, descriptor, javaProject)
            names.add(descriptor.name.asString())
            added = true
        }
    } while (added)

    return found.values.toList()
}

private fun KotlinType.inheritsFrom(fqName: String): Boolean = constructor.supertypes.any {
    it.constructor.declarationDescriptor?.fqNameSafe?.asString() == fqName || it.inheritsFrom(fqName)
}

private fun KtClassOrObject.superTypeNames(): List<String> = superTypeListEntries.mapNotNull { entry ->
    val name = (entry.typeReference?.typeElement as? KtUserType)?.referencedName ?: return@mapNotNull null
    // The class can be imported under another name
    containingKtFile.importDirectives.find { it.aliasName == name }?.importedFqName?.shortName()?.asString() ?: name
}

// The member of the class which implements or overrides the given one
private fun findDeclaredMember(member: CallableMemberDescriptor, subclass: ClassDescriptor): CallableMemberDescriptor? {
    val scope = subclass.unsubstitutedMemberScope
    val candidates: Collection<CallableMemberDescriptor> = when (member) {
        is PropertyDescriptor -> scope.getContributedVariables(member.name, NoLookupLocation.FROM_IDE)
        else -> scope.getContributedFunctions(member.name, NoLookupLocation.FROM_IDE)
    }
    val owner = member.containingDeclaration.fqNameSafe

    return candidates.find { candidate ->
        candidate.kind.isReal &&
                candidate.overriddenTreeUniqueAsSequence(false).any { it.containingDeclaration.fqNameSafe == owner }
    }
}

private fun findJavaMethod(member: CallableMemberDescriptor, type: IType): IMethod? {
    val declaration = DescriptorToSourceUtils.descriptorToDeclaration(member) as? KtDeclaration
    return declaration?.toLightElements()?.filterIsInstance<IMethod>()?.firstOrNull()
        ?: type.methods.find {
            val name = member.name.asString()
            val javaName = if (member is PropertyDescriptor) "get" + name.replaceFirstChar(Char::uppercaseChar) else name
            val parameters = (member as? FunctionDescriptor)?.valueParameters?.size ?: 0
            it.elementName == javaName && it.numberOfParameters == parameters
        }
}
