/*******************************************************************************
 * Copyright 2000-2014 JetBrains s.r.o.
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
@file:Suppress("DEPRECATION")

package org.jetbrains.kotlin.core.model

import com.intellij.codeInsight.*
import com.intellij.codeInsight.runner.JavaMainMethodProvider
import com.intellij.core.CoreApplicationEnvironment
import com.intellij.core.CoreJavaFileManager
import com.intellij.core.JavaCoreProjectEnvironment
import com.intellij.formatting.Formatter
import com.intellij.formatting.FormatterImpl
import com.intellij.formatting.KotlinLanguageCodeStyleSettingsProvider
import com.intellij.formatting.KotlinSettingsProvider
import com.intellij.lang.MetaLanguage
import com.intellij.lang.jvm.facade.JvmElementProvider
import com.intellij.mock.MockProject
import com.intellij.openapi.Disposable
import com.intellij.openapi.extensions.ExtensionPointName
import com.intellij.openapi.extensions.Extensions
import com.intellij.openapi.extensions.ExtensionsArea
import com.intellij.openapi.fileTypes.PlainTextFileType
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.psi.JavaModuleSystem
import com.intellij.psi.PsiElementFinder
import com.intellij.psi.PsiManager
import com.intellij.psi.augment.PsiAugmentProvider
import com.intellij.psi.codeStyle.*
import com.intellij.psi.impl.PsiElementFinderImpl
import com.intellij.psi.impl.PsiTreeChangePreprocessor
import com.intellij.psi.impl.compiled.ClsCustomNavigationPolicy
import com.intellij.psi.impl.file.impl.JavaFileManager
import org.eclipse.core.runtime.IPath
import org.eclipse.jdt.core.IJavaProject
import org.jetbrains.kotlin.K1Deprecation
import org.jetbrains.kotlin.asJava.KotlinAsJavaSupport
import org.jetbrains.kotlin.asJava.LightClassGenerationSupport
import org.jetbrains.kotlin.asJava.finder.JavaElementFinder
import org.jetbrains.kotlin.caches.resolve.KotlinCacheService
import org.jetbrains.kotlin.cli.common.CLIConfigurationKeys
import org.jetbrains.kotlin.cli.common.CliModuleVisibilityManagerImpl
import org.jetbrains.kotlin.cli.jvm.compiler.*
import org.jetbrains.kotlin.cli.jvm.index.JavaRoot
import org.jetbrains.kotlin.cli.jvm.index.JvmDependenciesDynamicCompoundIndex
import org.jetbrains.kotlin.cli.jvm.index.SingleJavaFileRootsIndex
import org.jetbrains.kotlin.config.CommonConfigurationKeys
import org.jetbrains.kotlin.config.CompilerConfiguration
import org.jetbrains.kotlin.core.log.KotlinLogger
import org.jetbrains.kotlin.core.resolve.BuiltInsReferenceResolver
import org.jetbrains.kotlin.core.resolve.KotlinCacheServiceImpl
import org.jetbrains.kotlin.core.resolve.KotlinSourceIndex
import org.jetbrains.kotlin.core.utils.KotlinImportInserterHelper
import org.jetbrains.kotlin.diagnostics.rendering.DefaultErrorMessages
import org.jetbrains.kotlin.idea.j2k.J2KPostProcessingRegistrar
import org.jetbrains.kotlin.idea.j2k.J2KPostProcessingRegistrarImpl
import org.jetbrains.kotlin.idea.j2k.J2kPostProcessing
import org.jetbrains.kotlin.idea.util.ImportInsertHelper
import org.jetbrains.kotlin.load.kotlin.ModuleVisibilityManager
import org.jetbrains.kotlin.resolve.CodeAnalyzerInitializer
import org.jetbrains.kotlin.resolve.diagnostics.DiagnosticSuppressor
import org.jetbrains.kotlin.resolve.extensions.SyntheticResolveExtension
import org.jetbrains.kotlin.resolve.jvm.diagnostics.DefaultErrorMessagesJvm
import org.jetbrains.kotlin.resolve.jvm.modules.JavaModuleResolver
import org.jetbrains.kotlin.scripting.definitions.ScriptDefinitionProvider
import org.jetbrains.kotlin.scripting.extensions.ScriptingResolveExtension
import java.io.File
import kotlin.reflect.KClass

@OptIn(K1Deprecation::class)
abstract class KotlinCommonEnvironment(disposable: Disposable) {
    val project: MockProject

    var hasError = false

    val projectEnvironment: JavaCoreProjectEnvironment
    private val roots = LinkedHashSet<JavaRoot>()

    val configuration = CompilerConfiguration()

    abstract val javaProject: IJavaProject

    init {
        projectEnvironment = object : JavaCoreProjectEnvironment(disposable, kotlinCoreApplicationEnvironment) {
            override fun preregisterServices() {
                registerProjectExtensionPoints(project.extensionArea)
                CoreApplicationEnvironment.registerExtensionPoint(
                    project.extensionArea,
                    JvmElementProvider.EP_NAME,
                    JvmElementProvider::class.java
                )
            }

            override fun createCoreFileManager() = KotlinCliJavaFileManagerImpl(PsiManager.getInstance(project))
        }

        project = projectEnvironment.getProject()
        KotlinCoreEnvironment.registerPluginExtensionPoints(project)
        KotlinCoreEnvironment.registerProjectServices(project)

        with(project) {
            val scriptDefinitionProvider = EclipseScriptDefinitionProvider()
            registerService(ScriptDefinitionProvider::class.java, scriptDefinitionProvider)
            registerService(ModuleVisibilityManager::class.java, CliModuleVisibilityManagerImpl(true))

            // For j2k converter
            registerService(NullableNotNullManager::class.java, KotlinNullableNotNullManager(project))

            registerService(
                CoreJavaFileManager::class.java,
                project.getService(JavaFileManager::class.java) as CoreJavaFileManager
            )

            registerService(CodeStyleManager::class.java, DummyCodeStyleManager())
            registerService(BuiltInsReferenceResolver::class.java, BuiltInsReferenceResolver(project))
            registerService(KotlinSourceIndex::class.java, KotlinSourceIndex())
            registerService(KotlinCacheService::class.java, KotlinCacheServiceImpl(project))
            registerService(ImportInsertHelper::class.java, KotlinImportInserterHelper())

            registerService(ExternalAnnotationsManager::class.java, MockExternalAnnotationsManager())
            registerService(InferredAnnotationsManager::class.java, MockInferredAnnotationsManager())

            val traceHolder = CliTraceHolder(project).also {
                registerService(CodeAnalyzerInitializer::class.java, it)
            }

            CliLightClassGenerationSupport(traceHolder, project).also {
                registerService(LightClassGenerationSupport::class.java, it)
                registerService(CliLightClassGenerationSupport::class.java, it)
            }

            registerService(JavaModuleResolver::class.java, EclipseKotlinJavaModuleResolver())

            val area = extensionArea
            val javaFileManager = getService(JavaFileManager::class.java)
            (javaFileManager as KotlinCliJavaFileManagerImpl)
                .initialize(
                    JvmDependenciesDynamicCompoundIndex(shouldOnlyFindFirstClass = true),
                    arrayListOf(),
                    SingleJavaFileRootsIndex(arrayListOf()),
                    false,
                    null
                )
            area.getExtensionPoint<PsiElementFinder>(PsiElementFinder.EP.name)
                .registerExtension(PsiElementFinderImpl(this))
            val kotlinAsJavaSupport = CliKotlinAsJavaSupport(this, traceHolder)
            registerService(KotlinAsJavaSupport::class.java, kotlinAsJavaSupport)
            area.getExtensionPoint<PsiElementFinder>(PsiElementFinder.EP.name)
                .registerExtension(JavaElementFinder(this))
            area.getExtensionPoint(SyntheticResolveExtension.extensionPointName)
                .registerExtension(ScriptingResolveExtension())
        }

        configuration.put(CommonConfigurationKeys.MODULE_NAME, project.name)

        registerApplicationExtensionPointsAndExtensionsFrom()
    }

    fun getRoots(): Set<JavaRoot> = roots

    fun getVirtualFile(location: IPath): VirtualFile? {
        return kotlinCoreApplicationEnvironment.localFileSystem.findFileByIoFile(location.toFile())
    }

    fun getVirtualFileInJar(pathToJar: IPath, relativePath: String): VirtualFile? {
        return kotlinCoreApplicationEnvironment.jarFileSystem.findFileByPath("$pathToJar!/$relativePath")
    }

    fun isJarFile(pathToJar: IPath): Boolean {
        val jarFile = kotlinCoreApplicationEnvironment.jarFileSystem.findFileByPath("$pathToJar!/")
        return jarFile != null && jarFile.isValid
    }

    protected fun addToClasspath(path: File, rootType: JavaRoot.RootType? = null) {
        if (path.isFile) {
            val jarFile = kotlinCoreApplicationEnvironment.jarFileSystem.findFileByPath("$path!/")
            if (jarFile == null) {
                KotlinLogger.logWarning("Can't find jar: $path")
                return
            }

            projectEnvironment.addJarToClassPath(path)

            val type = rootType ?: JavaRoot.RootType.BINARY
            roots.add(JavaRoot(jarFile, type))
        } else {
            val root = kotlinCoreApplicationEnvironment.localFileSystem.findFileByPath(path.absolutePath)
            if (root == null) {
                KotlinLogger.logWarning("Can't find jar: $path")
                return
            }

            projectEnvironment.addSourcesToClasspath(root)

            val type = rootType ?: JavaRoot.RootType.SOURCE
            roots.add(JavaRoot(root, type))
        }
    }

    companion object {
        val kotlinCoreApplicationEnvironment: KotlinCoreApplicationEnvironment by lazy {
            // The platform classes look for an installed IDEA without it
            setupIdeaStandaloneExecution()
            createKotlinCoreApplicationEnvironment(Disposer.newDisposable("Root Disposable"))
        }
    }
}

// The environment is shared with the bundled compiler. A separate one would replace the global application
// for the time of a compilation and leave the editor without the registry of file types after it.
@OptIn(K1Deprecation::class)
private fun createKotlinCoreApplicationEnvironment(disposable: Disposable): KotlinCoreApplicationEnvironment =
    KotlinCoreEnvironment.getOrCreateApplicationEnvironment(
        disposable,
        CompilerConfiguration().apply {
            put(CLIConfigurationKeys.INTELLIJ_PLUGIN_ROOT, KOTLIN_COMPILER_PATH)
        },
        KotlinCoreApplicationEnvironmentMode.Production
    ).apply {
        registerAppExtensionPoints()

        registerFileType(PlainTextFileType.INSTANCE, "xml")

        application.registerService(Formatter::class.java, FormatterImpl())
        application.registerService(ScriptDefinitionProvider::class.java, EclipseScriptDefinitionProvider())
        application.registerService(J2KPostProcessingRegistrar::class.java, object : J2KPostProcessingRegistrar {
            override val processings: Collection<J2kPostProcessing>
                get() = emptyList()

            override fun priority(processing: J2kPostProcessing): Int = 0
        })
        application.registerService(CodeStyleSettingsService::class.java, CodeStyleSettingsServiceImpl())
    }

private fun registerProjectExtensionPoints(area: ExtensionsArea) {
    CoreApplicationEnvironment.registerExtensionPoint(area, PsiTreeChangePreprocessor.EP.name, PsiTreeChangePreprocessor::class.java)
    CoreApplicationEnvironment.registerExtensionPoint(area, PsiElementFinder.EP.name, PsiElementFinder::class.java)
}

@Suppress("LocalVariableName")
private fun registerApplicationExtensionPointsAndExtensionsFrom() {
    val EP_ERROR_MSGS =
        ExtensionPointName.create<DefaultErrorMessages.Extension>("org.jetbrains.defaultErrorMessages.extension")
    registerExtensionPointInRoot(DiagnosticSuppressor.EP_NAME, DiagnosticSuppressor::class)
    registerExtensionPointInRoot(EP_ERROR_MSGS, DefaultErrorMessages.Extension::class)

    registerExtensionPointInRoot(CodeStyleSettingsProvider.EXTENSION_POINT_NAME, KotlinSettingsProvider::class)
    registerExtensionPointInRoot(
        LanguageCodeStyleSettingsProvider.EP_NAME,
        KotlinLanguageCodeStyleSettingsProvider::class
    )
    registerExtensionPointInRoot(JavaModuleSystem.EP_NAME, JavaModuleSystem::class)

    with(Extensions.getRootArea()) {
        getExtensionPoint(EP_ERROR_MSGS).registerExtension(DefaultErrorMessagesJvm())
        getExtensionPoint(CodeStyleSettingsProvider.EXTENSION_POINT_NAME).registerExtension(KotlinSettingsProvider())
        getExtensionPoint(LanguageCodeStyleSettingsProvider.EP_NAME).registerExtension(
            KotlinLanguageCodeStyleSettingsProvider()
        )
    }
}

private fun registerAppExtensionPoints() {
    registerExtensionPointInRoot(ContainerProvider.EP_NAME, ContainerProvider::class)
    registerExtensionPointInRoot(ClsCustomNavigationPolicy.EP_NAME, ClsCustomNavigationPolicy::class)
    //TODO
    //registerExtensionPointInRoot(ClassFileDecompilers.EP_NAME, ClassFileDecompilers.Decompiler::class)

    // For j2k converter
    registerExtensionPointInRoot(PsiAugmentProvider.EP_NAME, PsiAugmentProvider::class)
    registerExtensionPointInRoot(JavaMainMethodProvider.EP_NAME, JavaMainMethodProvider::class)

    CoreApplicationEnvironment.registerExtensionPoint(
        Extensions.getRootArea(),
        MetaLanguage.EP_NAME,
        MetaLanguage::class.java
    )
}

private fun <T : Any> registerExtensionPoint(
    area: ExtensionsArea,
    extensionPointName: ExtensionPointName<T>,
    aClass: KClass<out T>
) {
    CoreApplicationEnvironment.registerExtensionPoint(area, extensionPointName, aClass.java)
}

private fun <T : Any> registerExtensionPointInRoot(extensionPointName: ExtensionPointName<T>, aClass: KClass<out T>) {
    registerExtensionPoint(Extensions.getRootArea(), extensionPointName, aClass)
}
