/*******************************************************************************
* Copyright 2000-2015 JetBrains s.r.o.
*
* Licensed under the Apache License, Version 2.0 (the "License");
* you may not use this file except in compliance with the License.
* You may obtain a copy of the License at
*
* http://www.apache.org/licenses/LICENSE-2.0
*
* Unless required by applicable law or agreed to in writing, software
* distributed under the License is distributed on an "AS IS" BASIS,
* WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
* See the License for the specific language governing permissions and
* limitations under the License.
*
*******************************************************************************/
package org.jetbrains.kotlin.core.asJava

import org.eclipse.core.resources.IFile
import org.eclipse.core.resources.IProject
import org.eclipse.core.runtime.Path
import org.eclipse.jdt.core.JavaCore
import org.jetbrains.kotlin.backend.jvm.JvmIrCodegenFactory
import org.jetbrains.kotlin.cli.common.messages.MessageCollector
import org.jetbrains.kotlin.codegen.state.GenerationState
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.core.builder.KotlinPsiManager
import org.jetbrains.kotlin.core.filesystem.KotlinLightClassManager
import org.jetbrains.kotlin.core.model.KotlinEnvironment
import org.jetbrains.kotlin.core.resolve.EclipseAnalyzerFacadeForJVM
import org.jetbrains.kotlin.core.model.KotlinJavaManager
import org.jetbrains.kotlin.core.preferences.languageVersionSettings
import org.jetbrains.kotlin.psi.KtFile

object KotlinLightClassGeneration {

    fun updateLightClasses(project: IProject, affectedFiles: Set<IFile>, resourcesTreeBlocked: Boolean = false) {
        if (!KotlinJavaManager.hasLinkedKotlinBinFolder(project)) return

        KotlinPsiManager.recreateSourcesForProject(JavaCore.create(project))

        KotlinLightClassManager.getInstance(project).computeLightClassesSources()
        KotlinLightClassManager.getInstance(project).updateLightClasses(affectedFiles, resourcesTreeBlocked)
    }

    /** Returns content of all the class files made of [jetFiles] by their names. */
    fun buildLightClasses(eclipseProject: IProject, jetFiles: List<KtFile>): Map<String, ByteArray> {
        val environment = KotlinEnvironment.getEnvironment(eclipseProject)

        // The generator stores its data in the results of the analysis, and they are not thread safe.
        // So it can't share them with the editor or with other threads which read light classes.
        val analysisResult = EclipseAnalyzerFacadeForJVM.analyzeSources(environment, jetFiles).analysisResult

        val configuration = CompilerConfiguration().apply {
            put(CommonConfigurationKeys.LANGUAGE_VERSION_SETTINGS, environment.compilerProperties.languageVersionSettings)
            put(CommonConfigurationKeys.MESSAGE_COLLECTOR_KEY, MessageCollector.NONE)
        }

        val state = GenerationState(
                environment.project,
                analysisResult.moduleDescriptor,
                configuration,
                LightClassBuilderFactory(),
                ignoreErrors = true)

        // Declarations of other files are not compiled together with the requested ones, so they are left as stubs
        val settings = JvmIrCodegenFactory.IdeCodegenSettings(shouldStubAndNotLinkUnboundSymbols = true)
        JvmIrCodegenFactory(configuration, ideCodegenSettings = settings)
                .convertAndGenerate(jetFiles, state, analysisResult.bindingContext)

        return state.factory.asList()
                .filter { it.relativePath.endsWith(".class") }
                .associate { Path(it.relativePath).lastSegment() to it.asByteArray() }
    }
}
