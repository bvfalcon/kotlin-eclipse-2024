package org.jetbrains.kotlin.ui.builder

import org.eclipse.core.resources.IFile
import org.eclipse.core.resources.IMarker
import org.eclipse.core.resources.IProject
import org.eclipse.core.resources.IWorkspace
import org.eclipse.core.resources.IWorkspaceRunnable
import org.eclipse.core.resources.ResourcesPlugin
import org.eclipse.core.runtime.IProgressMonitor
import org.eclipse.core.runtime.IStatus
import org.eclipse.core.runtime.Path
import org.eclipse.core.runtime.Status
import org.eclipse.core.runtime.jobs.Job
import org.eclipse.jdt.core.IJavaProject
import org.eclipse.jdt.core.JavaCore
import org.eclipse.jface.text.Document
import org.eclipse.ui.PlatformUI
import org.jetbrains.kotlin.cli.common.messages.CompilerMessageSeverity
import org.jetbrains.kotlin.core.builder.KotlinPsiManager
import org.jetbrains.kotlin.core.compiler.ProjectCompilers
import org.jetbrains.kotlin.core.launch.CompilerOutputElement
import org.jetbrains.kotlin.core.log.KotlinLogger
import org.jetbrains.kotlin.core.model.KotlinAnalysisProjectCache
import org.jetbrains.kotlin.core.utils.ProjectUtils
import org.jetbrains.kotlin.ui.editors.KotlinFileEditor
import org.jetbrains.kotlin.ui.editors.annotations.AnnotationManager
import org.jetbrains.kotlin.ui.editors.annotations.DiagnosticAnnotation
import org.jetbrains.kotlin.ui.editors.annotations.DiagnosticAnnotationUtil
import org.jetbrains.kotlin.ui.editors.annotations.KotlinLineAnnotationsReconciler
import org.jetbrains.kotlin.ui.editors.annotations.endOffset
import org.jetbrains.kotlin.ui.editors.quickfix.removeMarkers
import java.util.concurrent.ConcurrentHashMap

/**
 * Problems of projects having their own compiler are reported by that compiler. The bundled one is older and
 * takes new language features for errors.
 */
object ProjectCompilerCheck {
    private const val DELAY_MS = 300L
    private const val DEPENDENCY_TIMEOUT_MS = 60_000L

    private val jobs = ConcurrentHashMap<IProject, CheckJob>()

    /** Errors found by the bundled compiler in the code that the project compiler has accepted. */
    private val falseErrors = ConcurrentHashMap<IFile, Set<String>>()

    fun isUsedFor(project: IProject): Boolean = ProjectCompilers.find(project) != null

    fun schedule(project: IProject) {
        jobs.computeIfAbsent(project, ::CheckJob).schedule(DELAY_MS)
    }

    /** Leaves only those annotations of the bundled compiler that may be true. */
    fun filterAnnotations(file: IFile, annotations: List<DiagnosticAnnotation>): List<DiagnosticAnnotation> {
        if (!isUsedFor(file.project)) return annotations
        if (!jobs.containsKey(file.project)) schedule(file.project)

        val known = falseErrors[file] ?: return annotations
        return annotations.filterNot { it.isError && it.key in known }
    }

    private val DiagnosticAnnotation.isError
        get() = markerSeverity == IMarker.SEVERITY_ERROR

    private val DiagnosticAnnotation.key
        get() = "${diagnostic?.factory?.name ?: "SYNTAX"}:$markedText"

    private class CheckJob(private val project: IProject) : Job("Checking ${project.name} with its Kotlin compiler") {
        init {
            priority = DECORATE
        }

        override fun belongsTo(family: Any?): Boolean = family === ProjectCompilerCheck

        override fun run(monitor: IProgressMonitor): IStatus {
            if (!project.isAccessible) {
                jobs.remove(project)
                return Status.OK_STATUS
            }

            val javaProject = JavaCore.create(project)
            waitForBuildAndDependencies(javaProject, monitor)

            val files = KotlinPsiManager.getFilesByProject(project).filter { it.exists() }
            val stamps = files.associateWith { it.modificationStamp }

            val checkResult = ProjectCompilers.check(javaProject) ?: return Status.OK_STATUS
            val result = checkResult.compilerResult
            if (monitor.isCanceled) return Status.CANCEL_STATUS
            if (stamps.any { (file, stamp) -> file.modificationStamp != stamp }) {
                schedule(DELAY_MS)
                return Status.OK_STATUS
            }

            val bundled = DiagnosticAnnotationUtil.INSTANCE.handleDiagnostics(
                KotlinAnalysisProjectCache.getAnalysisResult(javaProject).bindingContext.diagnostics
            )
            files.filter { it.exists() }.forEach { DiagnosticAnnotationUtil.INSTANCE.addParsingDiagnosticAnnotations(it, bundled) }

            val root = ResourcesPlugin.getWorkspace().root
            val messages = result.compilerOutput.list
                .filter { it.messageSeverity.isError || it.messageSeverity.isWarning }
                .groupBy { message -> message.messageLocation?.path?.let { root.getFileForLocation(Path(it)) } }
            val hasErrorsInFiles = messages.any { (file, list) -> file != null && list.any { it.messageSeverity.isError } }

            val isCompilerWorking = result.compiledCorrectly() || hasErrorsInFiles
            if (!isCompilerWorking) {
                val reason = result.compilerOutput.list.filter { it.messageSeverity.isError }.joinToString("\n") { it.message }
                KotlinLogger.logWarning("${project.name} can't be checked with its Kotlin compiler: $reason")
            }
            val checkedFiles = files.filter { file ->
                file.exists() && checkResult.sources.any { file.location.toFile().startsWith(it) }
            }

            ResourcesPlugin.getWorkspace().run(IWorkspaceRunnable {
                for (file in checkedFiles) {
                    file.removeMarkers()
                    val annotations = bundled[file].orEmpty()
                    if (isCompilerWorking) {
                        messages[file].orEmpty().forEach { addMarker(file, it, annotations) }
                    } else {
                        // The compiler itself doesn't work, the log has the reason
                        annotations.forEach { AnnotationManager.addProblemMarker(it, file) }
                    }
                }
            }, null, IWorkspace.AVOID_UPDATE, monitor)

            if (isCompilerWorking) {
                checkedFiles.forEach { file ->
                    val errorLines = messages[file].orEmpty()
                        .filter { it.messageSeverity.isError }
                        .mapNotNullTo(hashSetOf()) { it.messageLocation?.line }
                    val (confirmed, unconfirmed) =
                        bundled[file].orEmpty().filter { it.isError }.partition { it.line + 1 in errorLines }
                    falseErrors[file] = unconfirmed.mapTo(hashSetOf()) { it.key } - confirmed.map { it.key }.toSet()
                }
            }
            refreshEditors()
            return Status.OK_STATUS
        }

        private fun waitForBuildAndDependencies(javaProject: IJavaProject, monitor: IProgressMonitor) {
            // A build holds the rule, and classes of Java projects are ready only after it
            Job.getJobManager().beginRule(project, monitor)
            Job.getJobManager().endRule(project)

            ProjectUtils.getDependencyProjects(javaProject).filter { it != project }.forEach {
                jobs[it]?.join(DEPENDENCY_TIMEOUT_MS, monitor)
            }
        }

        private fun addMarker(file: IFile, message: CompilerOutputElement, bundled: List<DiagnosticAnnotation>) {
            val severity =
                if (message.messageSeverity.isError) IMarker.SEVERITY_ERROR else IMarker.SEVERITY_WARNING
            val location = message.messageLocation ?: return
            val document = Document(file.contents.use { it.readBytes().toString(charset(file.charset)) })
            val line = location.line.coerceIn(1, document.numberOfLines)
            val lineInfo = document.getLineInformation(line - 1)
            val start = lineInfo.offset + (location.column - 1).coerceIn(0, lineInfo.length)

            // The same problem found by the bundled compiler has quick fixes
            val same = bundled.find { it.line == line - 1 && it.offset == start && it.markerSeverity == severity }
            if (same != null) {
                AnnotationManager.addProblemMarker(same, file).apply {
                    setAttribute(IMarker.MESSAGE, message.message)
                    setAttribute(IMarker.LINE_NUMBER, line)
                    setAttribute(IMarker.LOCATION, "line $line")
                    setAttribute(IMarker.CHAR_END, same.endOffset)
                }
                return
            }

            val lineEnd = lineInfo.offset + lineInfo.length
            var end = start
            while (end < lineEnd && Character.isJavaIdentifierPart(document.getChar(end))) end++
            if (end == start) end = (start + 1).coerceAtMost(document.length)

            file.createMarker(AnnotationManager.MARKER_PROBLEM_TYPE).setAttributes(
                mapOf(
                    IMarker.MESSAGE to message.message,
                    IMarker.SEVERITY to severity,
                    IMarker.CHAR_START to start,
                    IMarker.CHAR_END to end,
                    IMarker.LINE_NUMBER to line,
                    IMarker.LOCATION to "line $line",
                    AnnotationManager.ONLY_PROJECT_COMPILER to true
                )
            )
        }

        private fun refreshEditors() {
            PlatformUI.getWorkbench().workbenchWindows
                .flatMap { it.pages.asList() }
                .flatMap { it.editorReferences.asList() }
                .mapNotNull { it.getEditor(false) as? KotlinFileEditor }
                .forEach { editor ->
                    val file = editor.eclipseFile?.takeIf { it.project == project } ?: return@forEach
                    try {
                        KotlinLineAnnotationsReconciler.reconcile(file, editor)
                    } catch (e: Exception) {
                        KotlinLogger.logWarning("Can't update annotations of ${file.name}: $e")
                    }
                }
        }
    }
}
