package org.jetbrains.kotlin.core.script.template

import java.io.File
import kotlin.script.dependencies.Environment
import kotlin.script.dependencies.ScriptContents
import kotlin.script.experimental.dependencies.DependenciesResolver
import kotlin.script.experimental.dependencies.ScriptDependencies

class ProjectFilesResolver : DependenciesResolver {
    override fun resolve(scriptContents: ScriptContents, environment: Environment): DependenciesResolver.ResolveResult {
        val classpath = (environment["eclipseProjectClasspath"] as? String)
            ?.split(File.pathSeparator)
            ?.map { File(it) }
            .orEmpty()

        return DependenciesResolver.ResolveResult.Success(ScriptDependencies(classpath = classpath))
    }
}