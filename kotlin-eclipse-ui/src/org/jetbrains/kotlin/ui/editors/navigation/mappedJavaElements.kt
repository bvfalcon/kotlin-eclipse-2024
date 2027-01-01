package org.jetbrains.kotlin.ui.editors.navigation

import org.eclipse.jdt.core.IJavaElement
import org.eclipse.jdt.core.IJavaProject
import org.eclipse.jdt.core.IMethod
import org.eclipse.jdt.core.IType
import org.jetbrains.kotlin.builtins.jvm.JavaToKotlinClassMap
import org.jetbrains.kotlin.descriptors.ClassDescriptor
import org.jetbrains.kotlin.descriptors.DeclarationDescriptor
import org.jetbrains.kotlin.descriptors.FunctionDescriptor
import org.jetbrains.kotlin.descriptors.PropertyDescriptor
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameSafe
import org.jetbrains.kotlin.resolve.descriptorUtil.fqNameUnsafe

/**
 * The Java class behind a Kotlin one. Built-in classes like kotlin.collections.Collection exist only in Kotlin,
 * at run time java.util.Collection is used instead of it.
 */
fun findJavaClass(descriptor: ClassDescriptor, javaProject: IJavaProject): IType? =
    javaProject.findType(descriptor.fqNameSafe.asString())
        ?: JavaToKotlinClassMap.mapKotlinToJava(descriptor.fqNameUnsafe)
            ?.let { javaProject.findType(it.asSingleFqName().asString()) }

/**
 * The Java declaration of a class or a member which has no Kotlin source, for example `stream` of a Kotlin list.
 */
fun findJavaDeclaration(descriptor: DeclarationDescriptor, javaProject: IJavaProject): IJavaElement? {
    if (descriptor is ClassDescriptor) return findJavaClass(descriptor, javaProject)

    val owner = descriptor.containingDeclaration as? ClassDescriptor ?: return null
    val type = findJavaClass(owner, javaProject) ?: return null
    val name = descriptor.name.asString()
    val parametersCount = when (descriptor) {
        is FunctionDescriptor -> descriptor.valueParameters.size
        is PropertyDescriptor -> 0
        else -> return null
    }

    // The member can be declared in a superclass, for example stream() of a list is declared by Collection
    val types = sequenceOf(type) + sequence { yieldAll(type.newSupertypeHierarchy(null).getAllSupertypes(type).asList()) }
    return types
        .flatMap { it.methods.asSequence() }
        .filter { it.elementName == name && it.numberOfParameters == parametersCount }
        .firstOrNull<IMethod>()
}
