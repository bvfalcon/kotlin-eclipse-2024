package org.jetbrains.kotlin.core.compiler

import org.eclipse.jdt.core.IJavaProject
import org.jetbrains.kotlin.cli.common.arguments.K2JVMCompilerArguments
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageLocation
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity.ERROR
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity.EXCEPTION
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSourceLocation
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.cli.common.ExitCode
import org.jetbrains.kotlin.cli.jvm.K2JVMCompiler
import org.jetbrains.kotlin.core.filesystem.KotlinLightClassManager.Companion.KOTLIN_TOUCHED_FILES_FILE_NAME
import org.jetbrains.kotlin.core.launch.CompilerOutputData
import org.jetbrains.kotlin.core.launch.CompilerOutputParser
import org.jetbrains.kotlin.core.launch.KotlinCLICompiler
import org.jetbrains.kotlin.core.log.KotlinLogger
import org.jetbrains.kotlin.core.preferences.KotlinProperties
import org.jetbrains.kotlin.core.model.KOTLIN_COMPILER_PATH
import org.jetbrains.kotlin.core.model.KotlinCommonEnvironment
import org.jetbrains.kotlin.core.model.KotlinEnvironment
import org.jetbrains.kotlin.core.preferences.CompilerPlugin
import org.jetbrains.kotlin.core.utils.DependencyResolverException
import org.jetbrains.kotlin.core.utils.ProjectUtils
import org.jetbrains.kotlin.K1Deprecation
import org.jetbrains.kotlin.build.report.DoNothingBuildReporter
import org.jetbrains.kotlin.incremental.BuildHistoryJvmICRunner
import org.jetbrains.kotlin.incremental.ChangedFiles
import org.jetbrains.kotlin.incremental.IncrementalCompilationFeatures
import org.jetbrains.kotlin.incremental.multiproject.EmptyModulesApiHistory
import java.io.*
import org.eclipse.jdt.launching.JavaRuntime

object KotlinCompiler {

    private fun compileKotlinFiles(
            javaProject: IJavaProject,
            compilation: (IJavaProject, File, List<File>) -> KotlinCompilerResult
    ): KotlinCompilerResult =
            ProjectUtils.getSrcOutDirectories(javaProject)
                    .groupingBy { it.second }.fold(mutableListOf<File>()) { list, key ->
                        list.apply { add(key.first) }
                    }.onEach { (out) ->
                        val tempFile = File(out, KOTLIN_TOUCHED_FILES_FILE_NAME).takeIf { it.exists() }
                        tempFile?.readLines()?.map(::File)?.flatMap { tempFileToDelete ->
                            val tempName = tempFileToDelete.nameWithoutExtension
                            val tempFiles = tempFileToDelete.parentFile?.listFiles(FileFilter { it.name == "$tempName.class" || (it.name.startsWith("$tempName$") && it.name.endsWith(".class")) })
                            tempFiles?.toList() ?: emptyList()
                        }?.distinct()?.forEach(File::delete)
                        tempFile?.delete()
                        out.walkTopDown().filter { it.extension == "kt" }.forEach { it.delete() }
                    }.map { (out, sources) ->
                        compilation(javaProject, out, sources)
                    }.fold(KotlinCompilerResult(true, CompilerOutputData())) { previous, current ->
                        KotlinCompilerResult(previous.result and current.result, CompilerOutputData().apply {
                            previous.compilerOutput.list.union(current.compilerOutput.list).forEach {
                                add(it.messageSeverity, it.message, it.messageLocation)
                            }
                        })
                    }

    @JvmStatic
    fun compileKotlinFiles(javaProject: IJavaProject): KotlinCompilerResult =
            compileWithProjectCompiler(javaProject) ?: compileKotlinFiles(javaProject) { project, path, sources ->
                execKotlinCompiler(configureCompilerArguments(project, path.absolutePath, sources))
            }

    @JvmStatic
    fun compileIncrementallyFiles(
            javaProject: IJavaProject
    ): KotlinCompilerResult =
            compileWithProjectCompiler(javaProject) ?: compileKotlinFiles(javaProject) { project, path, sources ->
                execIncrementalKotlinCompiler(project, path.absoluteFile, sources)
            }

    private fun compileWithProjectCompiler(javaProject: IJavaProject): KotlinCompilerResult? =
            ProjectCompilers.find(javaProject.project)?.let { compiler ->
                compileKotlinFiles(javaProject) { project, path, sources ->
                    ProjectCompilers.compile(compiler, project, path, sources)
                }
            }

    internal fun getProjectJdkHome(javaProject: IJavaProject): String? =
            getJdkHome(javaProject, KotlinEnvironment.getEnvironment(javaProject.project).compilerProperties)

    internal fun parseOutput(output: String): CompilerOutputData =
            parseCompilerOutput(BufferedReader(StringReader(output))).compilerOutput

    @OptIn(K1Deprecation::class)
    private fun execIncrementalKotlinCompiler(
            javaProject: IJavaProject,
            outputDir: File,
            sourceDirs: List<File>
    ): KotlinCompilerResult {
        val arguments = getCompilerArguments(javaProject, outputDir)
        val messageCollector = CompilerMessageCollector()
        // The compiler has to use the application environment of the editor, so it must exist before the compiler
        KotlinCommonEnvironment.kotlinCoreApplicationEnvironment
        val cacheDir = File("${outputDir.parentFile.absolutePath}/cache").also { it.mkdirs() }
        val sourceFiles = sourceDirs.flatMap { dir -> dir.walk().filter { it.isFile && it.extension in setOf("kt", "java") } }
        arguments.javaSourceRoots = sourceDirs.map { it.absolutePath }.toTypedArray()
        BuildHistoryJvmICRunner(
                cacheDir, DoNothingBuildReporter, File(cacheDir, "build-history.bin"), null,
                EmptyModulesApiHistory, setOf("kt"), IncrementalCompilationFeatures.DEFAULT_CONFIGURATION
        ).compile(sourceFiles, arguments, messageCollector, ChangedFiles.DeterminableFiles.ToBeComputed)
        return messageCollector.getCompilerResult()
    }

    private fun execKotlinCompiler(arguments: Array<String>): KotlinCompilerResult = with(ByteArrayOutputStream()) {
        // The compiler has to use the application environment of the editor, so it must exist before the compiler
        KotlinCommonEnvironment.kotlinCoreApplicationEnvironment
        val exitCode = KotlinCLICompiler.doMain(K2JVMCompiler(), PrintStream(this), arguments)
        // Otherwise a failed build before launch leaves no trace but a ClassNotFoundException
        if (exitCode != ExitCode.OK) KotlinLogger.logWarning("Kotlin compiler finished with $exitCode: ${this}")
        parseCompilerOutput(BufferedReader(StringReader(this.toString())))
    }

    private fun getCompilerArguments(javaProject: IJavaProject, outputDir: File) = K2JVMCompilerArguments().apply {
        val kotlinProperties =
                KotlinEnvironment.getEnvironment(javaProject.project).compilerProperties

        kotlinHome = ProjectUtils.ktHome
        destination = outputDir.absolutePath
        moduleName = "kotlin-eclipse-plugin"

        val jdkHomePath = getJdkHome(javaProject, kotlinProperties)
        if (jdkHomePath != null) {
            jdkHome = jdkHomePath
        } else {
            noJdk = true
        }

        noStdlib = true
        skipMetadataVersionCheck = true
        skipPrereleaseCheck = true
        jvmTarget = kotlinProperties.jvmTarget.description
        intellijPluginRoot = KOTLIN_COMPILER_PATH
        languageVersion = kotlinProperties.languageVersion.versionString
        apiVersion = kotlinProperties.apiVersion.versionString

        val pluginClasspathsList = mutableListOf<String>()
        val pluginOptionsList = mutableListOf<String>()

        kotlinProperties.compilerPlugins.entries.forEach { plugin ->
            plugin.jarPath?.takeIf { plugin.active }?.let { jarPath ->
                pluginClasspathsList.add(jarPath.replace("\$KOTLIN_HOME", ProjectUtils.ktHome))
                plugin.args.forEach { arg ->
                    pluginOptionsList.add("plugin: $arg")
                }
            }
        }

        pluginClasspaths = pluginClasspathsList.toTypedArray()
        pluginOptions = pluginOptionsList.toTypedArray()

        val tempFiles = try {
            ProjectUtils.collectClasspathWithDependenciesForLaunch(javaProject, jdkHomePath == null)
        } catch (e: DependencyResolverException) {
            e.resolvedFiles
        }

        classpath = tempFiles.joinToString(separator = System.getProperty("path.separator")) { it.absolutePath }
    }

    /**
     * JDK home to pass to the compiler, or null to take the JRE libraries from the classpath.
     * Since Java 9 the JRE classpath consists of jrt-fs.jar only, and the compiler can't read
     * the JDK classes from it, so it needs the home of the project's JRE.
     */
    private fun getJdkHome(javaProject: IJavaProject, properties: KotlinProperties): String? =
            properties.jdkHome?.takeUnless { it.isBlank() }
                    ?: JavaRuntime.getVMInstall(javaProject)?.installLocation
                            ?.takeIf { File(it, "lib/jrt-fs.jar").isFile }
                            ?.absolutePath

    private fun configureCompilerArguments(
            javaProject: IJavaProject, outputDir: String, sourceDirs: List<File>
    ): Array<String> = with(mutableListOf<String>()) {
        val kotlinProperties =
                KotlinEnvironment.getEnvironment(javaProject.project).compilerProperties

        add("-kotlin-home")
        add(ProjectUtils.ktHome)

        val jdkHomePath = getJdkHome(javaProject, kotlinProperties)
        if (jdkHomePath != null) {
            add("-jdk-home")
            add(jdkHomePath)
        } else {
            add("-no-jdk")
        }


        add("-no-stdlib") // Because we add runtime into the classpath
        add("-Xskip-metadata-version-check") // Libraries may be compiled with a newer Kotlin
        add("-Xskip-prerelease-check")

        add("-jvm-target")
        add(kotlinProperties.jvmTarget.description)

        add("-language-version")
        add(kotlinProperties.languageVersion.versionString)

        add("-api-version")
        add(kotlinProperties.apiVersion.versionString)

        kotlinProperties.compilerPlugins.entries.forEach { plugin ->
            addAll(configurePlugin(plugin))
        }

        kotlinProperties.compilerFlags?.takeUnless { it.isBlank() }?.split("\\s+".toRegex())?.let {
            addAll(it)
        }

        add("-classpath")

        val tempFiles = try {
            ProjectUtils.collectClasspathWithDependenciesForLaunch(javaProject, jdkHomePath == null)
        } catch (e: DependencyResolverException) {
            e.resolvedFiles
        }

        add(tempFiles.joinToString(separator = System.getProperty("path.separator")) { it.absolutePath })

        add("-d")
        add(outputDir)

        addAll(sourceDirs.map {
            it.absolutePath
        })

        toTypedArray()
    }

    private fun configurePlugin(plugin: CompilerPlugin): Collection<String> = mutableListOf<String>().apply {
        plugin.jarPath?.takeIf { plugin.active }?.let { jarPath ->
            add("-Xplugin=${jarPath.replace("\$KOTLIN_HOME", ProjectUtils.ktHome)}")
            plugin.args.forEach { arg ->
                add("-P")
                add("plugin: $arg")
            }
        }
    }

    private class CompilerMessageCollector : MessageCollector {
        var hasErrors = false
        val severities: MutableList<CompilerMessageSeverity> = mutableListOf()
        val compilerOutput = CompilerOutputData()

        override fun report(
                severity: CompilerMessageSeverity,
                message: String,
                location: CompilerMessageSourceLocation?
        ) {
            hasErrors == hasErrors || severity.isError
            severities.add(severity)
            if (location != null) {
                val messageLocation = CompilerMessageLocation.create(location.path, location.line, location.column, location.lineContent)
                compilerOutput.add(severity, message, messageLocation)
            } else {
                compilerOutput.add(severity, message, null)
            }
        }

        override fun hasErrors(): Boolean = hasErrors

        override fun clear() {
            hasErrors = false
        }

        fun getCompilerResult(): KotlinCompilerResult =
                KotlinCompilerResult(severities.firstOrNull { it == ERROR || it == EXCEPTION } == null, compilerOutput)
    }

    private fun parseCompilerOutput(reader: Reader): KotlinCompilerResult {
        val messageCollector = CompilerMessageCollector()

        CompilerOutputParser.parseCompilerMessagesFromReader(messageCollector, reader)

        return messageCollector.getCompilerResult()
    }
}

class KotlinCompilerResult(val result: Boolean, val compilerOutput: CompilerOutputData) {

    fun compiledCorrectly() = result
}