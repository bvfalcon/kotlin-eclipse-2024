package org.jetbrains.kotlin.maven.configuration

import org.apache.maven.plugin.BuildPluginManager
import org.apache.maven.plugin.MojoExecution
import org.eclipse.core.resources.IProject
import org.eclipse.core.runtime.CoreException
import org.eclipse.core.runtime.IProgressMonitor
import org.eclipse.core.runtime.NullProgressMonitor
import org.eclipse.core.runtime.Status
import org.eclipse.m2e.core.MavenPlugin
import org.eclipse.m2e.core.embedder.ICallable
import org.eclipse.m2e.core.project.IMavenProjectFacade
import org.jetbrains.kotlin.core.compiler.ProjectCompiler
import org.jetbrains.kotlin.core.compiler.ProjectCompilerProvider
import org.jetbrains.kotlin.core.log.KotlinLogger
import java.io.File
import java.net.URLClassLoader
import java.util.jar.JarFile

/** Takes the compiler, its plugins and arguments from kotlin-maven-plugin of the project. */
class MavenProjectCompilerProvider : ProjectCompilerProvider {

    /** m2e creates a new facade after every change in pom.xml, so the facade is a good place for a cache. */
    override fun getProjectCompiler(project: IProject): ProjectCompiler? {
        val facade = MavenPlugin.getMavenProjectRegistry().getProject(project) ?: return null
        synchronized(facade) {
            (facade.getSessionProperty(CACHE_KEY) as? CachedCompiler)?.let { return it.compiler }

            val compiler = try {
                findCompiler(facade, NullProgressMonitor())
            } catch (e: Exception) {
                KotlinLogger.logError("Can't get the Kotlin compiler of ${project.name}, the bundled one will be used", e)
                null
            }
            facade.setSessionProperty(CACHE_KEY, CachedCompiler(compiler))
            return compiler
        }
    }

    private fun findCompiler(facade: IMavenProjectFacade, monitor: IProgressMonitor): ProjectCompiler? {
        val mavenProject = facade.getMavenProject(monitor)
        val execution = facade.getMojoExecutions(GROUP_ID, MAVEN_PLUGIN_ID, monitor, "compile", "test-compile")
            .let { all -> all.find { it.goal == "compile" } ?: all.firstOrNull() } ?: return null

        val classpath = facade.createExecutionContext().execute(mavenProject, ICallable { context, _ ->
            val plugins = context.componentLookup.lookup(BuildPluginManager::class.java)
            try {
                val descriptor = plugins.loadPlugin(
                    execution.plugin, mavenProject.remotePluginRepositories, context.repositorySession
                )
                (plugins.getPluginRealm(context.session, descriptor) as URLClassLoader).urLs.map { File(it.toURI()) }
            } catch (e: Exception) {
                throw CoreException(Status.error("Can't resolve ${execution.plugin.id}", e))
            }
        }, monitor)

        if (classpath.none { it.name.startsWith("kotlin-compiler") }) {
            KotlinLogger.logWarning("${execution.plugin.id} doesn't contain a compiler, the bundled one will be used")
            return null
        }

        return ProjectCompiler(
            version = execution.version,
            classpath = classpath,
            moduleName = mavenProject.artifactId,
            arguments = getArguments(facade, execution, classpath, monitor)
        )
    }

    private fun getArguments(
        facade: IMavenProjectFacade, execution: MojoExecution, classpath: List<File>, monitor: IProgressMonitor
    ): List<String> = buildList {
        fun <T> parameter(name: String, type: Class<T>): T? =
            facade.getMojoParameterValue(execution, name, type, monitor)

        fun strings(name: String): List<String> =
            parameter(name, List::class.java).orEmpty().mapNotNull { it?.toString()?.trim() }.filter { it.isNotEmpty() }

        fun addOption(option: String, parameterName: String) {
            parameter(parameterName, String::class.java)?.takeIf { it.isNotBlank() }?.let {
                add(option)
                add(it)
            }
        }

        addOption("-language-version", "languageVersion")
        addOption("-api-version", "apiVersion")
        addOption("-jvm-target", "jvmTarget")
        if (parameter("javaParameters", Boolean::class.javaObjectType) == true) add("-java-parameters")
        if (parameter("nowarn", Boolean::class.javaObjectType) == true) add("-nowarn")

        val plugins = strings("compilerPlugins").mapNotNull { name ->
            COMPILER_PLUGINS[name].also {
                if (it == null) KotlinLogger.logWarning("Unknown Kotlin compiler plugin '$name' in ${facade.project.name}")
            }
        }
        plugins.map { it.jarName }.distinct().forEach { jarName ->
            // Jars like kotlin-maven-noarg contain the plugin too but register only a part of what they contain,
            // the compiler silently goes on without the rest
            val jar = classpath.filter { jarName in it.name && isCompilerPlugin(it) }
                .minByOrNull { if ("compiler-plugin" in it.name) 0 else 1 }
            if (jar != null) add("-Xplugin=${jar.absolutePath}")
            else KotlinLogger.logWarning("Kotlin compiler plugin '$jarName' isn't in dependencies of ${execution.plugin.id}")
        }
        plugins.mapNotNull { plugin -> plugin.preset?.let { "plugin:${plugin.id}:preset=$it" } }.forEach {
            add("-P")
            add(it)
        }
        // Options look like "all-open:annotation=com.example.Open"
        strings("pluginOptions").forEach { option ->
            val plugin = COMPILER_PLUGINS[option.substringBefore(':')]?.takeIf { it in plugins } ?: return@forEach
            add("-P")
            add("plugin:${plugin.id}:${option.substringAfter(':')}")
        }

        addAll(strings("args"))
    }

    private fun isCompilerPlugin(jar: File): Boolean =
        jar.isFile && JarFile(jar).use { file ->
            COMPILER_PLUGIN_SERVICES.any { file.getEntry("META-INF/services/$it") != null }
        }

    private class CachedCompiler(val compiler: ProjectCompiler?)

    private class CompilerPlugin(val jarName: String, val id: String, val preset: String? = null)

    private companion object {
        const val GROUP_ID = "org.jetbrains.kotlin"
        const val MAVEN_PLUGIN_ID = "kotlin-maven-plugin"

        val CACHE_KEY: String = MavenProjectCompilerProvider::class.java.name

        val COMPILER_PLUGIN_SERVICES = listOf(
            "org.jetbrains.kotlin.compiler.plugin.CompilerPluginRegistrar",
            "org.jetbrains.kotlin.compiler.plugin.ComponentRegistrar"
        )

        /** Names from the compilerPlugins section of kotlin-maven-plugin. */
        val COMPILER_PLUGINS = mapOf(
            "all-open" to CompilerPlugin("allopen", "org.jetbrains.kotlin.allopen"),
            "spring" to CompilerPlugin("allopen", "org.jetbrains.kotlin.allopen", "spring"),
            "no-arg" to CompilerPlugin("noarg", "org.jetbrains.kotlin.noarg"),
            "jpa" to CompilerPlugin("noarg", "org.jetbrains.kotlin.noarg", "jpa"),
            "kotlinx-serialization" to CompilerPlugin("serialization", "org.jetbrains.kotlinx.serialization"),
            "sam-with-receiver" to CompilerPlugin("sam-with-receiver", "org.jetbrains.kotlin.samWithReceiver"),
            "lombok" to CompilerPlugin("lombok", "org.jetbrains.kotlin.lombok"),
            "power-assert" to CompilerPlugin("power-assert", "org.jetbrains.kotlin.powerassert")
        )
    }
}
