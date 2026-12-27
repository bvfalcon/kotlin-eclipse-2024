package org.jetbrains.kotlin.maven.configuration

import org.apache.maven.model.Plugin
import org.apache.maven.project.MavenProject
import org.codehaus.plexus.util.xml.Xpp3Dom
import org.eclipse.core.resources.ProjectScope
import org.eclipse.core.runtime.IProgressMonitor
import org.eclipse.m2e.core.project.configurator.AbstractProjectConfigurator
import org.eclipse.m2e.core.project.configurator.ProjectConfigurationRequest
import org.eclipse.m2e.jdt.AbstractSourcesGenerationProjectConfigurator
import org.eclipse.m2e.jdt.IClasspathDescriptor
import org.jetbrains.kotlin.config.ApiVersion
import org.jetbrains.kotlin.config.JvmTarget
import org.jetbrains.kotlin.config.LanguageVersion
import org.jetbrains.kotlin.core.KotlinClasspathContainer
import org.jetbrains.kotlin.core.formatting.KotlinCodeStyleManager
import org.jetbrains.kotlin.core.model.KotlinEnvironment
import org.jetbrains.kotlin.core.model.KotlinNature
import org.jetbrains.kotlin.core.preferences.KotlinCodeStyleProperties

private const val GROUP_ID = "org.jetbrains.kotlin"
private const val MAVEN_PLUGIN_ID = "kotlin-maven-plugin"

class KotlinMavenProjectConfigurator : AbstractSourcesGenerationProjectConfigurator() {

    override fun configure(request: ProjectConfigurationRequest, monitor: IProgressMonitor) {
        val mavenProject = request.mavenProject
        val plugin: Plugin = mavenProject.buildPlugins
            .find { checkCoordinates(it, GROUP_ID, MAVEN_PLUGIN_ID) } ?: return

        val compilerProperties = KotlinEnvironment.getEnvironment(request.mavenProjectFacade.project).projectCompilerProperties
        var configurationChanged = false

        fun configureProperty(
            attributeName: String? = null,
            propertyPath: String? = null,
            isChangingConfiguration: Boolean = true,
            callback: (String) -> Unit
        ) {
            MavenAttributeAccessor(attributeName, propertyPath)
                .getFrom(mavenProject, plugin)
                ?.also(callback)
                ?.also { configurationChanged = configurationChanged || isChangingConfiguration }
        }


        // The language version of a project is the version of its Kotlin plugin, unless it's set explicitly
        plugin.version?.let(::closestLanguageVersion)?.takeIf { it != compilerProperties.languageVersion }?.let {
            compilerProperties.languageVersion = it
            configurationChanged = true
        }

        configureProperty("languageVersion", "kotlin.compiler.languageVersion") {
            compilerProperties.languageVersion = closestLanguageVersion(it) ?: LanguageVersion.LATEST_STABLE
        }

        configureProperty("apiVersion", "kotlin.compiler.apiVersion") {
            compilerProperties.apiVersion = ApiVersion.parse(it)
                    ?: ApiVersion.createByLanguageVersion(compilerProperties.languageVersion)
        }

        configureProperty("jvmTarget", "kotlin.compiler.jvmTarget") {
            compilerProperties.jvmTarget = closestJvmTarget(it)
        }

        getCompilerFlags(plugin.configuration)?.also {
            compilerProperties.compilerFlags = it
            configurationChanged = true
        }

        configureProperty(propertyPath = "kotlin.code.style", isChangingConfiguration = false) { alias ->
            KotlinCodeStyleManager.buildsystemAliases[alias]?.let {
                with(KotlinCodeStyleProperties(ProjectScope(request.mavenProjectFacade.project))) {
                    codeStyleId = it
                    globalsOverridden = true
                    saveChanges()
                }
            }
        }

        if (configurationChanged) {
            compilerProperties.globalsOverridden = true
            compilerProperties.saveChanges()
        }
    }

    override fun configureRawClasspath(
        request: ProjectConfigurationRequest, classpath: IClasspathDescriptor,
        monitor: IProgressMonitor
    ) {
        if (hasKotlinMavenPlugin(request.mavenProject)) {
            classpath.addEntry(KotlinClasspathContainer.CONTAINER_ENTRY)
            AbstractProjectConfigurator.addNature(request.mavenProjectFacade.project, KotlinNature.KOTLIN_NATURE, monitor)
        }
    }

    /** Versions which the bundled compiler doesn't support are replaced with the closest one it can work with. */
    private fun closestLanguageVersion(version: String): LanguageVersion? {
        val (major, minor) = version.split('.', '-').map { it.toIntOrNull() }.takeIf { it.size >= 2 } ?: return null
        if (major == null || minor == null) return null

        return LanguageVersion.values()
            .filter { it >= LanguageVersion.FIRST_SUPPORTED && it <= LanguageVersion.LATEST_STABLE }
            .let { supported -> supported.lastOrNull { it.major < major || it.major == major && it.minor <= minor } ?: supported.first() }
    }

    private fun closestJvmTarget(target: String): JvmTarget {
        JvmTarget.fromString(target)?.let { return it }

        val latest = JvmTarget.values().maxByOrNull { it.majorVersion } ?: JvmTarget.DEFAULT
        val isNewer = target.toIntOrNull()?.let { it > latest.description.toInt() } ?: false
        return if (isNewer) latest else JvmTarget.DEFAULT
    }

    private fun getCompilerFlags(configuration: Any?): String? =
        (configuration as? Xpp3Dom)
            ?.getChild("args")
            ?.children
            ?.filter { it.name == "arg" }
            ?.map { it.value }
            ?.takeIf { it.isNotEmpty() }
            ?.joinToString(separator = " ")

    private fun hasKotlinMavenPlugin(mavenProject: MavenProject): Boolean =
        mavenProject.buildPlugins.any { checkCoordinates(it, GROUP_ID, MAVEN_PLUGIN_ID) }

    private fun checkCoordinates(buildPlugin: Plugin, groupId: String, artifactId: String): Boolean =
        groupId == buildPlugin.groupId && artifactId == buildPlugin.artifactId
}