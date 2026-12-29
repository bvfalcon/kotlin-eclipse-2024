package org.jetbrains.kotlin.core.imports

import org.jetbrains.kotlin.incremental.components.NoLookupLocation
import org.jetbrains.kotlin.name.Name
import org.jetbrains.kotlin.descriptors.*
import org.jetbrains.kotlin.descriptors.impl.DeclarationDescriptorVisitorEmptyBodies
import org.jetbrains.kotlin.name.FqName
import org.jetbrains.kotlin.resolve.scopes.MemberScope

class FunctionImportFinder(
    val filter: (CallableDescriptor) -> Boolean
) : DeclarationDescriptorVisitorEmptyBodies<List<CallableDescriptor>, List<String>>() {
    override fun visitModuleDeclaration(
        descriptor: ModuleDescriptor,
        data: List<String>
    ): List<CallableDescriptor> = descriptor.getPackage(FqName.ROOT).accept(this, data)

    override fun visitPackageViewDescriptor(
        descriptor: PackageViewDescriptor,
        data: List<String>
    ): List<CallableDescriptor> = visitMemberScope(descriptor.memberScope, data)

    override fun visitFunctionDescriptor(
        descriptor: FunctionDescriptor,
        data: List<String>
    ): List<CallableDescriptor> = visitMember(descriptor)

    override fun visitPropertyDescriptor(
        descriptor: PropertyDescriptor,
        data: List<String>
    ): List<CallableDescriptor> = visitMember(descriptor)

    private fun visitMemberScope(
        scope: MemberScope,
        data: List<String>
    ): List<CallableDescriptor> {
        val possiblePackageLevelFunctions =
            data.filter { it.substringBefore('.', "").endsWith("Kt") }
                .map { it.substringAfter('.') }

        val groupedEntries = (data + possiblePackageLevelFunctions).groupByQualifier()
        // The members are asked by their names: listing all of them loads every class of a package
        return groupedEntries.keys.filter(Name::isValidIdentifier).map(Name::identifier)
            .flatMap { name ->
                scope.getContributedFunctions(name, NoLookupLocation.FROM_IDE) +
                        scope.getContributedVariables(name, NoLookupLocation.FROM_IDE) +
                        listOfNotNull(scope.getContributedClassifier(name, NoLookupLocation.FROM_IDE))
            }
            .flatMap { it.accept(this, groupedEntries[it.name.asString()].orEmpty()) }
    }

    private fun visitMember(descriptor: CallableDescriptor): List<CallableDescriptor> =
        if (filter(descriptor)) listOf(descriptor) else emptyList()


    override fun visitDeclarationDescriptor(
        descriptor: DeclarationDescriptor,
        data: List<String>
    ): List<FunctionDescriptor> =
        emptyList()
}

private fun Iterable<String>.groupByQualifier() = groupBy(
    keySelector = { it.substringBefore('.') },
    valueTransform = { it.substringAfter('.', "") }
)