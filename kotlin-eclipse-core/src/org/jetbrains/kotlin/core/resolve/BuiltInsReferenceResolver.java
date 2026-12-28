/*
 * Copyright 2010-2015 JetBrains s.r.o.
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
 */

package org.jetbrains.kotlin.core.resolve;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.SystemInfo;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.vfs.VirtualFileManager;
import com.intellij.psi.PsiDirectory;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.util.containers.ContainerUtil;
import com.intellij.util.io.URLUtil;
import kotlin.Unit;
import kotlin.collections.CollectionsKt;
import org.eclipse.core.resources.IProject;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.kotlin.analyzer.common.CommonPlatformAnalyzerServices;
import org.jetbrains.kotlin.builtins.DefaultBuiltIns;
import org.jetbrains.kotlin.builtins.KotlinBuiltIns;
import org.jetbrains.kotlin.builtins.StandardNames;
import org.jetbrains.kotlin.core.preferences.KotlinPropertiesExtensionsKt;
import org.jetbrains.kotlin.container.DslKt;
import org.jetbrains.kotlin.container.StorageComponentContainer;
import org.jetbrains.kotlin.context.ContextKt;
import org.jetbrains.kotlin.context.MutableModuleContext;
import org.jetbrains.kotlin.core.log.KotlinLogger;
import org.jetbrains.kotlin.core.model.KotlinEnvironment;
import org.jetbrains.kotlin.core.utils.ProjectUtils;
import org.jetbrains.kotlin.descriptors.*;
import org.jetbrains.kotlin.frontend.di.InjectionKt;
import org.jetbrains.kotlin.lexer.KtTokens;
import org.jetbrains.kotlin.name.ClassId;
import org.jetbrains.kotlin.name.Name;
import org.jetbrains.kotlin.platform.CommonPlatforms;
import org.jetbrains.kotlin.psi.KtFile;
import org.jetbrains.kotlin.renderer.DescriptorRenderer;
import org.jetbrains.kotlin.resolve.BindingTraceContext;
import org.jetbrains.kotlin.resolve.CompilerEnvironment;
import org.jetbrains.kotlin.resolve.descriptorUtil.DescriptorUtilsKt;
import org.jetbrains.kotlin.resolve.lazy.ResolveSession;
import org.jetbrains.kotlin.resolve.lazy.declarations.FileBasedDeclarationProviderFactory;
import org.jetbrains.kotlin.resolve.scopes.DescriptorKindFilter;
import org.jetbrains.kotlin.resolve.scopes.MemberScope;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.*;

public class BuiltInsReferenceResolver {
    private static final String RUNTIME_SRC_ROOT = "jar:file:"+ ProjectUtils.buildLibPath("kotlin-stdlib-sources")+ "!/";

    // Most of the built-ins have an "expect" declaration in the common sources and an "actual" one in the JVM sources
    private static final String JVM_SRC_DIR = RUNTIME_SRC_ROOT + "jvmMain/kotlin";
    private static final String COMMON_SRC_DIR = RUNTIME_SRC_ROOT + "commonMain/kotlin";

    // Modifiers in the sources can differ from the compiled declarations, for example "actual" exists only in the sources
    private static final DescriptorRenderer SIGNATURE_RENDERER = DescriptorRenderer.Companion.withOptions(options -> {
        options.setModifiers(Collections.emptySet());
        options.setIncludeAdditionalModifiers(false);
        options.setWithDefinedIn(false);
        options.setDefaultParameterValueRenderer(null);
        return Unit.INSTANCE;
    });

    private volatile ModuleDescriptor moduleDescriptor;
    private volatile PackageFragmentDescriptor builtinsPackageFragment = null;
    private final Project myProject;

    public BuiltInsReferenceResolver(Project project) {
        myProject = project;
        initialize();
    }
    
    @NotNull
    public static BuiltInsReferenceResolver getInstance(@NotNull IProject eclipseProject) {
        Project ideaProject = KotlinEnvironment.Companion.getEnvironment(eclipseProject).getProject();
        return ideaProject.getService(BuiltInsReferenceResolver.class);
    }

    private void initialize() {
        Set<KtFile> jetBuiltInsFiles = getBuiltInSourceFiles();
        if (jetBuiltInsFiles.isEmpty()) {
            return;
        }

        Map<ModuleCapability<?>, Object> tempCapabilities = Collections.emptyMap();
        MutableModuleContext newModuleContext = ContextKt.ContextForNewModule(
                ContextKt.ProjectContext(myProject, "Context for built-ins resolver module"),
                Name.special("<built-ins resolver module>"), 
                DefaultBuiltIns.getInstance(),
                null, tempCapabilities);
        newModuleContext.setDependencies(newModuleContext.getModule());

        StorageComponentContainer container = InjectionKt.createContainerForLazyResolve(
                newModuleContext,
                new FileBasedDeclarationProviderFactory(newModuleContext.getStorageManager(), jetBuiltInsFiles),
                new BindingTraceContext(myProject),
                CommonPlatforms.INSTANCE.getDefaultCommonPlatform(),
                CommonPlatformAnalyzerServices.INSTANCE,
                CompilerEnvironment.INSTANCE,
                KotlinPropertiesExtensionsKt.getDefaultLanguageVersionSettings());
        
        ResolveSession resolveSession = DslKt.getService(container, ResolveSession.class);
        
        newModuleContext.initializeModuleContents(resolveSession.getPackageFragmentProvider());
        
        PackageViewDescriptor packageView = newModuleContext.getModule().getPackage(
                StandardNames.BUILT_INS_PACKAGE_FQ_NAME);
        List<PackageFragmentDescriptor> fragments = packageView.getFragments();
        
        moduleDescriptor = newModuleContext.getModule();
        builtinsPackageFragment = CollectionsKt.single(fragments);
    }

    @NotNull
    private Set<KtFile> getBuiltInSourceFiles() {
        Map<String, KtFile> files = getKotlinFiles(JVM_SRC_DIR);
        // Some of the built-ins, for example Function, exist only in the common sources
        getKotlinFiles(COMMON_SRC_DIR).forEach((name, file) -> {
            if (!files.containsKey(name) && !hasExpectDeclarations(file)) {
                files.put(name, file);
            }
        });
        return new HashSet<KtFile>(files.values());
    }

    private static boolean hasExpectDeclarations(@NotNull KtFile file) {
        return ContainerUtil.exists(file.getDeclarations(), declaration -> declaration.hasModifier(KtTokens.EXPECT_KEYWORD));
    }

    @NotNull
    private Map<String, KtFile> getKotlinFiles(@NotNull String directoryUrl) {
        Map<String, KtFile> result = new HashMap<String, KtFile>();
        VirtualFile directory = getSourceVirtualFile(directoryUrl);
        PsiDirectory psiDirectory = directory != null ? PsiManager.getInstance(myProject).findDirectory(directory) : null;
        if (psiDirectory == null) {
            KotlinLogger.logWarning("Sources of built-in classes are not found: " + directoryUrl);
            return result;
        }
        for (PsiFile file : psiDirectory.getFiles()) {
            if (file instanceof KtFile) {
                result.put(file.getName(), (KtFile) file);
            }
        }
        return result;
    }

    @Nullable
    private VirtualFile getSourceVirtualFile(@NotNull String url) {
        try {
            return VirtualFileManager.getInstance().findFileByUrl(convertPathFromURL(new URL(url)));
        } catch (MalformedURLException e) {
            return null;
        }
    }

    //the method is a copy of com.intellij.openapi.vfs.VfsUtilCore.convertFromUrl(URL)
    private String convertPathFromURL(URL url) {
        String protocol = url.getProtocol();
        String path = url.getPath();
        if (protocol.equals("jar")) {
          if (StringUtil.startsWith(path, "file:")) {
            try {
              URL subURL = new URL(path);
              path = subURL.getPath();
            }
            catch (MalformedURLException e) {
                //VfsBundle.message("url.parse.unhandled.exception")
              throw new RuntimeException("Malformed URL!", e);
            }
          }
          else {
            throw new RuntimeException(new IOException("Url Parse Error" + url.toExternalForm()));
              //VfsBundle.message("url.parse.error", url.toExternalForm())
          }
        }
        if (SystemInfo.isWindows) {
          while (!path.isEmpty() && path.charAt(0) == '/') {
            path = path.substring(1, path.length());
          }
        }

        path = URLUtil.unescapePercentSequences(path);
        String fromUrl = protocol + "://" + path;
        return fromUrl;
    }

    @Nullable
    private DeclarationDescriptor findCurrentDescriptorForMember(@NotNull MemberDescriptor originalDescriptor) {
        DeclarationDescriptor containingDeclaration = findCurrentDescriptor(originalDescriptor.getContainingDeclaration());
        MemberScope memberScope = getMemberScope(containingDeclaration);
        if (memberScope == null) return null;

        String renderedOriginal = SIGNATURE_RENDERER.render(originalDescriptor);
        Collection<? extends DeclarationDescriptor> descriptors;
        if (originalDescriptor instanceof ConstructorDescriptor && containingDeclaration instanceof ClassDescriptor) {
            descriptors = ((ClassDescriptor) containingDeclaration).getConstructors();
        }
        else {
            descriptors = memberScope.getContributedDescriptors(DescriptorKindFilter.ALL, MemberScope.Companion.getALL_NAME_FILTER());
        }
        for (DeclarationDescriptor member : descriptors) {
            if (renderedOriginal.equals(SIGNATURE_RENDERER.render(member))) {
                return member;
            }
        }
        return null;
    }

    @Nullable
    public DeclarationDescriptor findCurrentDescriptor(@NotNull DeclarationDescriptor originalDescriptor) {
        //if there's no sources
        if (moduleDescriptor == null) {
            return null;
        }
        
        if (!KotlinBuiltIns.isBuiltIn(originalDescriptor)) {
            return null;
        }
        
        if (originalDescriptor instanceof ClassDescriptor) {
            ClassId classId = DescriptorUtilsKt.getClassId((ClassDescriptor) originalDescriptor);
            if (classId == null) return null;
            
            return FindClassInModuleKt.findClassAcrossModuleDependencies(moduleDescriptor, classId);
        }
        
        if (originalDescriptor instanceof PackageFragmentDescriptor) {
            return StandardNames.BUILT_INS_PACKAGE_FQ_NAME.equals(((PackageFragmentDescriptor) originalDescriptor).getFqName())
                   ? builtinsPackageFragment
                   : null;
        }
        
        if (originalDescriptor instanceof MemberDescriptor) {
            return findCurrentDescriptorForMember((MemberDescriptor) originalDescriptor);
        }
        
        return null;
    }

    @Nullable
    private static MemberScope getMemberScope(@Nullable DeclarationDescriptor parent) {
        if (parent instanceof ClassDescriptor) {
            return ((ClassDescriptor) parent).getDefaultType().getMemberScope();
        }
        else if (parent instanceof PackageFragmentDescriptor) {
            return ((PackageFragmentDescriptor) parent).getMemberScope();
        }
        else {
            return null;
        }
    }
}
