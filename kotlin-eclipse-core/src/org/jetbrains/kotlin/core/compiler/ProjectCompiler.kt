package org.jetbrains.kotlin.core.compiler

import org.eclipse.core.resources.IProject
import org.eclipse.core.runtime.Platform
import org.eclipse.jdt.core.IJavaProject
import org.eclipse.jdt.core.JavaCore
import org.jetbrains.kotlin.core.Activator
import org.jetbrains.kotlin.core.launch.CompilerOutputData
import org.jetbrains.kotlin.core.log.KotlinLogger
import org.jetbrains.kotlin.core.model.loadExecutableEP
import org.jetbrains.kotlin.core.utils.DependencyResolverException
import org.jetbrains.kotlin.core.utils.ProjectUtils
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.lang.reflect.InvocationTargetException
import java.net.URLClassLoader
import java.util.concurrent.ConcurrentHashMap

/**
 * The Kotlin compiler a project is built with outside of Eclipse.
 *
 * @property classpath the compiler itself with everything it needs to run
 * @property arguments command line arguments from the build file, without sources, classpath and output
 */
data class ProjectCompiler(
    val version: String,
    val classpath: List<File>,
    val moduleName: String,
    val arguments: List<String>
)

/** Implementations are registered in the `org.jetbrains.kotlin.core.projectCompiler` extension point. */
interface ProjectCompilerProvider {
    /** Called on every build, so the result should be cached. */
    fun getProjectCompiler(project: IProject): ProjectCompiler?
}

object ProjectCompilers {
    private const val EXTENSION_POINT_ID = "org.jetbrains.kotlin.core.projectCompiler"

    private val isEnabled = System.getProperty("kotlin.eclipse.projectCompiler") != "false"

    private val providers by lazy {
        loadExecutableEP<ProjectCompilerProvider>(EXTENSION_POINT_ID, isCaching = true).mapNotNull { it.createProvider() }
    }

    private val checkedClasses = ConcurrentHashMap<IProject, List<File>>()

    /** Returns null if the project has to be compiled with the compiler bundled into the plugin. */
    fun find(project: IProject): ProjectCompiler? =
        if (isEnabled) providers.firstNotNullOfOrNull { it.getProjectCompiler(project) } else null

    /** Compiles sources that share an output folder. */
    fun compile(
        compiler: ProjectCompiler,
        javaProject: IJavaProject,
        output: File,
        sources: List<File>
    ): KotlinCompilerResult {
        // Main classes are compiled before test ones, which can access their internal members
        val main = ProjectUtils.getSrcOutDirectories(javaProject).takeWhile { it.second != output }
        return ProjectCompilerRunner.run(
            compiler,
            getArguments(
                compiler, javaProject, output, sources,
                main.map { it.second }.distinct(), main.map { it.first }, getClasspath(javaProject)
            )
        ).also { result ->
            if (!result.compiledCorrectly()) {
                val messages = result.compilerOutput.list.joinToString("\n") {
                    "${it.messageSeverity}: ${it.message} (${it.messageLocation})"
                }
                KotlinLogger.logWarning("Kotlin compiler ${compiler.version} failed:\n$messages")
            }
        }
    }

    /** @property sources source folders the compiler has got to */
    class CheckResult(val compilerResult: KotlinCompilerResult, val sources: List<File>)

    /**
     * Compiles the project without touching its output folders, only to find out what the compiler thinks about it.
     * Returns null if the project doesn't have its own compiler.
     */
    @Synchronized
    fun check(javaProject: IJavaProject): CheckResult? = check(javaProject, hashSetOf())

    private fun check(javaProject: IJavaProject, visited: MutableSet<IProject>): CheckResult? {
        val project = javaProject.project
        val compiler = find(project) ?: return null
        visited.add(project)

        // Kotlin classes of other projects appear in their output folders only before launch
        val dependencies = ProjectUtils.getDependencyProjects(javaProject)
        dependencies.filter { !checkedClasses.containsKey(it) && it !in visited }.forEach { check(JavaCore.create(it), visited) }

        val stateFolder = Platform.getStateLocation(Platform.getBundle(Activator.PLUGIN_ID))
            .append("checked").append(project.name).toFile()
        val newClasses = File(stateFolder, "new").also { it.deleteRecursively() }

        val groups = ProjectUtils.getSrcOutDirectories(javaProject).groupBy({ it.second }, { it.first })
        val classpath = dependencies.flatMap { checkedClasses[it].orEmpty() } +
                getClasspath(javaProject).filter { it !in groups.keys }

        val compiled = arrayListOf<File>()
        val checkedSources = arrayListOf<File>()
        val output = CompilerOutputData()
        groups.values.forEachIndexed { index, sources ->
            val folder = File(newClasses, index.toString()).also { it.mkdirs() }
            val result = ProjectCompilerRunner.run(
                compiler, getArguments(compiler, javaProject, folder, sources, compiled, checkedSources, compiled + classpath)
            )
            checkedSources.addAll(sources)
            result.compilerOutput.list.forEach { output.add(it.messageSeverity, it.message, it.messageLocation) }
            // Tests can't be compiled without main classes. Classes of the last successful check stay available
            if (!result.compiledCorrectly()) return CheckResult(KotlinCompilerResult(false, output), checkedSources)
            compiled.add(folder)
        }

        val classes = File(stateFolder, "classes").also { it.deleteRecursively() }
        if (newClasses.renameTo(classes)) {
            checkedClasses[project] = compiled.map { File(classes, it.name) }
        } else {
            checkedClasses.remove(project)
        }
        return CheckResult(KotlinCompilerResult(true, output), checkedSources)
    }

    private fun getClasspath(javaProject: IJavaProject): List<File> {
        val files = try {
            ProjectUtils.collectClasspathWithDependenciesForLaunch(javaProject, false)
        } catch (e: DependencyResolverException) {
            e.resolvedFiles
        }.distinct()

        // The library from the Kotlin container is older than the one the project depends on
        val bundled = files.filterTo(hashSetOf()) { it.startsWith(ProjectUtils.ktHome) }
        val hasOwnLibrary = files.any { it !in bundled && it.name.matches(Regex("kotlin-stdlib-\\d.*\\.jar")) }
        return if (hasOwnLibrary) files.filter { it !in bundled } else files
    }

    private fun getArguments(
        compiler: ProjectCompiler,
        javaProject: IJavaProject,
        output: File,
        sources: List<File>,
        friends: List<File>,
        friendSources: List<File>,
        classpath: List<File>
    ): List<String> = buildList {
        add("-no-stdlib") // It comes from the classpath
        add("-no-reflect")

        val jdkHome = KotlinCompiler.getProjectJdkHome(javaProject)
        if (jdkHome != null) {
            add("-jdk-home")
            add(jdkHome)
        }

        add("-module-name")
        add(if (friends.isEmpty()) compiler.moduleName else "${compiler.moduleName}-test")
        if (friends.isNotEmpty()) {
            add("-Xfriend-paths=${friends.joinToString(",") { it.absolutePath }}")
            // Java classes of these folders are compiled after Kotlin ones
            add("-Xjava-source-roots=${friendSources.joinToString(",") { it.absolutePath }}")
        }

        addAll(compiler.arguments)

        add("-classpath")
        add(classpath.joinToString(File.pathSeparator) { it.absolutePath })
        add("-d")
        add(output.absolutePath)
        sources.forEach { add(it.absolutePath) }
    }
}

/** Runs compilers of any version in their own class loaders, where they don't meet the bundled one. */
private object ProjectCompilerRunner {
    private const val MAX_LOADED_COMPILERS = 2

    private val loaders = object : LinkedHashMap<List<File>, ClassLoader>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<List<File>, ClassLoader>): Boolean =
            size > MAX_LOADED_COMPILERS
    }

    @Synchronized
    fun run(compiler: ProjectCompiler, arguments: List<String>): KotlinCompilerResult {
        val loader = loaders.getOrPut(compiler.classpath) {
            URLClassLoader(
                "Kotlin ${compiler.version}",
                compiler.classpath.map { it.toURI().toURL() }.toTypedArray(),
                ClassLoader.getPlatformClassLoader()
            )
        }

        val output = ByteArrayOutputStream()
        val thread = Thread.currentThread()
        val contextLoader = thread.contextClassLoader
        thread.contextClassLoader = loader
        val exitCode = try {
            val compilerClass = loader.loadClass("org.jetbrains.kotlin.cli.jvm.K2JVMCompiler")
            val servicesClass = loader.loadClass("org.jetbrains.kotlin.config.Services")
            PrintStream(output, true, "UTF-8").use { stream ->
                compilerClass
                    .getMethod("execAndOutputXml", PrintStream::class.java, servicesClass, Array<String>::class.java)
                    .invoke(
                        compilerClass.getDeclaredConstructor().newInstance(),
                        stream,
                        servicesClass.getField("EMPTY").get(null),
                        arguments.toTypedArray()
                    ).toString()
            }
        } catch (e: InvocationTargetException) {
            KotlinLogger.logError("Kotlin compiler ${compiler.version} failed", e.targetException)
            "INTERNAL_ERROR"
        } catch (e: ReflectiveOperationException) {
            KotlinLogger.logError("Kotlin compiler ${compiler.version} can't be started", e)
            "INTERNAL_ERROR"
        } finally {
            thread.contextClassLoader = contextLoader
        }

        val text = output.toString("UTF-8")
        return KotlinCompilerResult(exitCode == "OK", KotlinCompiler.parseOutput(text))
    }
}
