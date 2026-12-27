import com.intellij.buildsupport.dependencies.PackageListFromSimpleFile
import com.intellij.buildsupport.resolve.http.HttpArtifact
import com.intellij.buildsupport.resolve.http.HttpArtifactsResolver
import com.intellij.buildsupport.resolve.http.idea.IntellijIdeaArtifactsResolver
import com.intellij.buildsupport.utils.FileUtils
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import java.nio.file.FileSystems
import java.nio.file.Files
import java.util.zip.ZipFile

buildscript {
    repositories {
        mavenCentral()
    }
    dependencies {
        classpath("org.ow2.asm:asm:9.8")
        classpath("org.ow2.asm:asm-tree:9.8")
    }
}

apply(plugin = "base")

// constants
val teamcityBaseUrl ="https://teamcity.jetbrains.com"
val ideaSdkUrl = "https://www.jetbrains.com/intellij-repository/releases/com/jetbrains/intellij/idea"

// properties that might/should be modifiable

//val kotlinCompilerTcBuildId: String = project.findProperty("kotlinCompilerTcBuildId") as String? ?: "3546752"
// id from https://plugins.jetbrains.com/plugin/6954-kotlin/versions
val kotlinPluginUpdateId = project.findProperty("kotlinPluginUpdateId") as String? ?: "286278" // Kotlin Plugin 1.8.10 for Idea 2022.2.5

// Version of the Kotlin IDE plugin. Its classes are used by the editor
val kotlinCompilerVersion: String = project.findProperty("kotlinCompilerVersion") as String? ?: "1.8.10"
// Version of the compiler and the standard library. 2.3.21 is the latest one with the K1 frontend, which the editor needs
val bundledKotlinVersion: String = project.findProperty("bundledKotlinVersion") as String? ?: "2.3.21"
val kotlinxVersion: String = project.findProperty("kolinxVersion") as String? ?: "1.8.0"
val tcArtifactsPath: String = project.findProperty("tcArtifactsPath") as String? ?: ""
// ideaVersion is a Build from https://www.jetbrains.com/idea/download/other.html
val ideaVersion: String = project.findProperty("ideaVersion") as String? ?: "222.4554.10" //Idea 2022.2.5
val kotlinIdeaCompatibleVersionMinor: String = project.findProperty("kotlinIdeaCompatibleVersionMinor") as String? ?: "2022.2"
val ignoreSources: Boolean = true//project.hasProperty("ignoreSources")

//directories
val testDataDir = file("${projectDir.parentFile}/kotlin-eclipse-ui-test/common_testData")
//TODO later refactor to the proper project dir
val testModuleLibDir = file("${projectDir.parentFile}/kotlin-eclipse-ui-test/lib")
//TODO later refactor to the proper project dir

val downloadDirName = "downloads$ideaVersion-$kotlinCompilerVersion"

val teamCityWorkingDir = project.findProperty("teamcity.buildsupport.workingDir")
val libDir = if (teamCityWorkingDir != null) file("$teamCityWorkingDir/lib") else file("lib")

val localTCArtifacts: Boolean = tcArtifactsPath.isNotBlank()
val downloadDir = if(localTCArtifacts) file(tcArtifactsPath) else file("$libDir/$downloadDirName")

/*val tcArtifactsResolver = KotlinCompilerTCArtifactsResolver(teamcityBaseUrl,
        project.hasProperty("lastSuccessfulBuild"),
        kotlinCompilerTcBuildId,
        kotlinCompilerVersion,
        kotlinIdeaCompatibleVersionMinor)*/

HttpArtifactsResolver.getProxyProps()["https.proxyHost"] = project.findProperty("https.proxyHost") ?: System.getProperty("https.proxyHost")
HttpArtifactsResolver.getProxyProps()["https.proxyPort"] = project.findProperty("https.proxyPort") ?: System.getProperty("https.proxyPort")
HttpArtifactsResolver.getProxyProps()["https.proxyUser"] = project.findProperty("https.proxyUser") ?: System.getProperty("https.proxyUser")
HttpArtifactsResolver.getProxyProps()["https.proxyPassword"] = project.findProperty("https.proxyPassword") ?: System.getProperty("https.proxyPassword")

val ideaArtifactsResolver = IntellijIdeaArtifactsResolver(ideaSdkUrl, ideaVersion)
val kotlinPluginArtifactsResolver = HttpArtifactsResolver("https://plugins.jetbrains.com")

val tempKotlinHttpArtifact = HttpArtifact("plugin/download?rel=true&updateId=$kotlinPluginUpdateId")

tasks.withType<Wrapper> {
    gradleVersion = "8.6"
}

val testFrameworkDependencies by configurations.creating
val kotlinxLibraries by configurations.creating
val kotlinLibraries by configurations.creating
val kotlinSources by configurations.creating

dependencies {
    testFrameworkDependencies("com.google.code.gson:gson:2.3.1")
    listOf("kotlin-compiler", "kotlin-stdlib", "kotlin-reflect", "kotlin-script-runtime",
            "kotlin-scripting-compiler", "kotlin-scripting-compiler-impl", "kotlin-scripting-common", "kotlin-scripting-jvm",
            "kotlin-allopen-compiler-plugin", "kotlin-noarg-compiler-plugin", "kotlin-sam-with-receiver-compiler-plugin").forEach {
        kotlinLibraries("org.jetbrains.kotlin:$it:$bundledKotlinVersion@jar")
    }
    kotlinSources("org.jetbrains.kotlin:kotlin-stdlib:$bundledKotlinVersion:sources@jar")
    kotlinxLibraries("org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:$kotlinxVersion") { isTransitive = false }
    kotlinxLibraries("org.jetbrains.kotlinx:kotlinx-coroutines-jdk8:$kotlinxVersion") { isTransitive = false }
}

repositories {
    mavenCentral()
}

tasks.named<Delete>("clean") {
    doLast {
        FileUtils.cleanDir(testDataDir)
        FileUtils.cleanDir(testModuleLibDir)
        FileUtils.cleanDirExceptSubDirName(libDir, downloadDirName)
    }
}

val deleteLibrariesFromLibFolder by tasks.registering {
    doFirst {
        libDir.listFiles()?.filter { it.isFile }?.forEach { it.deleteRecursively() }
    }
}

val downloadTestData by tasks.registering {
    val locallyDownloadedTestDataFile by extra {
        if(localTCArtifacts){
            file("$tcArtifactsPath/kotlin-test-data.zip")
        } else {
            file("$testDataDir/kotlin-test-data.zip")
        }
    }

    doLast {
        //TODO can we get the test data from somewhere?
        if (!localTCArtifacts && !locallyDownloadedTestDataFile.exists()) {
            //tcArtifactsResolver.downloadTo(tcArtifactsResolver.KOTLIN_TEST_DATA_ZIP, locallyDownloadedTestDataFile)
        }

        /*copy {
            from(zipTree(locallyDownloadedTestDataFile))
            into(testDataDir)
        }*/
    }
}

val downloadTestFrameworkDependencies by tasks.registering(Copy::class) {
    from(testFrameworkDependencies)
    into(testModuleLibDir)
}

val downloadKotlinCompilerPluginAndExtractSelectedJars by tasks.registering {
    dependsOn(deleteLibrariesFromLibFolder)

    val kotlinDownloadDir = file("$downloadDir/kotlin-$kotlinCompilerVersion/$kotlinIdeaCompatibleVersionMinor")
    val locallyDownloadedCompilerFile by extra {
        file(kotlinDownloadDir).listFiles()?.firstOrNull { it.name.startsWith("kotlin-plugin-") }
                ?: file("$kotlinDownloadDir/kotlin-plugin.zip")
    }

    doLast {
        if (!localTCArtifacts && !locallyDownloadedCompilerFile.exists()) {
            kotlinPluginArtifactsResolver.downloadTo(tempKotlinHttpArtifact, locallyDownloadedCompilerFile)
            //tcArtifactsResolver.downloadTo(tcArtifactsResolver.KOTLIN_PLUGIN_ZIP, locallyDownloadedCompilerFile)
        }

        copy {
            from(zipTree(locallyDownloadedCompilerFile))

            setIncludes(setOf("Kotlin/lib/kotlin-plugin.jar",
                    "Kotlin/lib/ide-common.jar",
                    "Kotlin/lib/kotlin-core.jar",
                    "Kotlin/lib/kotlin-idea.jar",
                    "Kotlin/lib/kotlin-common.jar",
                    "Kotlin/lib/kotlin-j2k-old.jar",
                    "Kotlin/lib/kotlin-j2k-new.jar",
                    "Kotlin/lib/kotlin-j2k-idea.jar",
                    "Kotlin/lib/kotlin-j2k-services.jar",
                    "Kotlin/lib/kotlin-frontend-independent.jar",
                    "Kotlin/lib/kotlin-formatter.jar",
                    "Kotlin/kotlinc/lib/annotations-13.0.jar"))

            includeEmptyDirs = false
            into(libDir)

            // flatten + rename
            eachFile {
                this.relativePath = RelativePath(true, this.name)
            }
        }
    }
}

val extractPackagesFromPlugin by tasks.registering(Jar::class) {
    dependsOn(downloadKotlinCompilerPluginAndExtractSelectedJars)
    dependsOn(downloadKotlinLibraries)

    from(zipTree("$libDir/kotlin-plugin.jar"))
    destinationDirectory.set(libDir)
    archiveFileName.set("kotlin-plugin-parts.jar")
    include("**")
    exclude("com/intellij/util/**")

    // The plugin contains its own copy of the scripting support, which doesn't match the bundled compiler
    val scriptingClasses by lazy {
        libDir.listFiles { file -> file.name.startsWith("kotlin-scripting-") }.orEmpty().flatMapTo(HashSet()) { jar ->
            ZipFile(jar).use { zip -> zip.entries().asSequence().map { it.name }.filter { it.endsWith(".class") }.toList() }
        }
    }
    exclude { it.path in scriptingClasses }

    doLast {
        file("$libDir/kotlin-plugin.jar").delete()
    }
}

/**
 * Classes of the Kotlin IDE plugin are compiled against an older compiler and call a few methods which don't exist
 * in the bundled one anymore. The methods are added to the compiler and delegate to their current counterparts.
 */
fun addMethodsForIdePlugin(jar: File) {
    FileSystems.newFileSystem(jar.toPath(), null as ClassLoader?).use { zip ->
        fun addMethod(owner: String, access: Int, name: String, descriptor: String, code: MethodVisitor.() -> Unit) {
            val classFile = zip.getPath("$owner.class")
            val node = ClassNode()
            ClassReader(Files.readAllBytes(classFile)).accept(node, 0)
            check(node.methods.none { it.name == name && it.desc == descriptor }) { "$owner.$name$descriptor already exists" }

            with(node.visitMethod(access or Opcodes.ACC_PUBLIC or Opcodes.ACC_SYNTHETIC, name, descriptor, null, null)) {
                visitCode()
                code()
                visitMaxs(0, 0)
                visitEnd()
            }

            val writer = ClassWriter(ClassWriter.COMPUTE_MAXS)
            node.accept(writer)
            Files.write(classFile, writer.toByteArray())
        }

        val project = "Lcom/intellij/openapi/project/Project;"

        val traceContext = "org/jetbrains/kotlin/resolve/BindingTraceContext"
        addMethod(traceContext, 0, "<init>", "()V") {
            visitVarInsn(Opcodes.ALOAD, 0)
            visitInsn(Opcodes.ACONST_NULL)
            visitMethodInsn(Opcodes.INVOKESPECIAL, traceContext, "<init>", "($project)V", false)
            visitInsn(Opcodes.RETURN)
        }

        val evaluator = "org/jetbrains/kotlin/resolve/constants/evaluate/ConstantExpressionEvaluator"
        val evaluatorParameters = "Lorg/jetbrains/kotlin/descriptors/ModuleDescriptor;Lorg/jetbrains/kotlin/config/LanguageVersionSettings;"
        val inlineConstTracker = "Lorg/jetbrains/kotlin/incremental/components/InlineConstTracker;"
        val defaultMarker = "ILkotlin/jvm/internal/DefaultConstructorMarker;"
        addMethod(evaluator, 0, "<init>", "($evaluatorParameters$project$inlineConstTracker$defaultMarker)V") {
            visitVarInsn(Opcodes.ALOAD, 0)
            visitVarInsn(Opcodes.ALOAD, 1)
            visitVarInsn(Opcodes.ALOAD, 2)
            visitVarInsn(Opcodes.ALOAD, 4)
            // The tracker is the 4th parameter of the old constructor and the 3rd one of the current
            visitVarInsn(Opcodes.ILOAD, 5)
            visitInsn(Opcodes.ICONST_1)
            visitInsn(Opcodes.ISHR)
            visitVarInsn(Opcodes.ALOAD, 6)
            visitMethodInsn(Opcodes.INVOKESPECIAL, evaluator, "<init>",
                    "($evaluatorParameters$inlineConstTracker$defaultMarker)V", false)
            visitInsn(Opcodes.RETURN)
        }

        val evaluateParameters = "L$evaluator;Lorg/jetbrains/kotlin/psi/KtExpression;" +
                "Lorg/jetbrains/kotlin/resolve/BindingTrace;Lorg/jetbrains/kotlin/types/KotlinType;"
        val compileTimeConstant = "Lorg/jetbrains/kotlin/resolve/constants/CompileTimeConstant;"
        addMethod(evaluator, Opcodes.ACC_STATIC, "evaluateExpression\$default",
                "(${evaluateParameters}ZILjava/lang/Object;)$compileTimeConstant") {
            for (i in 0..3) visitVarInsn(Opcodes.ALOAD, i)
            visitVarInsn(Opcodes.ILOAD, 5)
            visitVarInsn(Opcodes.ALOAD, 6)
            visitMethodInsn(Opcodes.INVOKESTATIC, evaluator, "evaluateExpression\$default",
                    "(${evaluateParameters}ILjava/lang/Object;)$compileTimeConstant", false)
            visitInsn(Opcodes.ARETURN)
        }

        val renderingUtils = "org/jetbrains/kotlin/renderer/RenderingUtilsKt"
        val name = "Lorg/jetbrains/kotlin/name/Name;"
        addMethod(renderingUtils, Opcodes.ACC_STATIC, "render", "($name)Ljava/lang/String;") {
            visitVarInsn(Opcodes.ALOAD, 0)
            visitInsn(Opcodes.ICONST_0)
            visitInsn(Opcodes.ICONST_1)
            visitInsn(Opcodes.ACONST_NULL)
            visitMethodInsn(Opcodes.INVOKESTATIC, renderingUtils, "render\$default",
                    "(${name}ZILjava/lang/Object;)Ljava/lang/String;", false)
            visitInsn(Opcodes.ARETURN)
        }

        addMethod("com/intellij/util/containers/ContainerUtil", Opcodes.ACC_STATIC or Opcodes.ACC_VARARGS, "set",
                "([Ljava/lang/Object;)Ljava/util/Set;") {
            visitTypeInsn(Opcodes.NEW, "java/util/HashSet")
            visitInsn(Opcodes.DUP)
            visitVarInsn(Opcodes.ALOAD, 0)
            visitMethodInsn(Opcodes.INVOKESTATIC, "java/util/Arrays", "asList", "([Ljava/lang/Object;)Ljava/util/List;", false)
            visitMethodInsn(Opcodes.INVOKESPECIAL, "java/util/HashSet", "<init>", "(Ljava/util/Collection;)V", false)
            visitInsn(Opcodes.ARETURN)
        }

        addMethod("com/intellij/openapi/util/text/Strings", Opcodes.ACC_STATIC, "isAscii", "(C)Z") {
            // c >>> 7 is 0 for ASCII characters and at least 1 for the others: (x - 1) >>> 31
            visitVarInsn(Opcodes.ILOAD, 0)
            visitIntInsn(Opcodes.BIPUSH, 7)
            visitInsn(Opcodes.IUSHR)
            visitInsn(Opcodes.ICONST_1)
            visitInsn(Opcodes.ISUB)
            visitIntInsn(Opcodes.BIPUSH, 31)
            visitInsn(Opcodes.IUSHR)
            visitInsn(Opcodes.IRETURN)
        }
    }
}

val extractPackagesFromKTCompiler by tasks.registering(Jar::class) {
    dependsOn(downloadKotlinCompilerPluginAndExtractSelectedJars)
    dependsOn(downloadKotlinLibraries)

    from(zipTree("$libDir/kotlin-compiler.jar"))
    destinationDirectory.set(libDir)
    archiveFileName.set("kotlin-compiler-tmp.jar")
    include("**")
    // The compiler contains stripped versions of these classes, the full ones are taken from IDEA
    exclude("com/intellij/openapi/util/text/HtmlChunk*")
    exclude("com/intellij/openapi/util/text/LineTokenizer*")
    exclude("com/intellij/util/containers/MultiMap*")
    exclude("com/intellij/util/containers/ObjectInt*")

    doLast {
        file("$libDir/kotlin-compiler.jar").delete()
        file("$libDir/kotlin-compiler-tmp.jar").renameTo(file("$libDir/kotlin-compiler.jar"))
        addMethodsForIdePlugin(file("$libDir/kotlin-compiler.jar"))
    }
}

val downloadIdeaDistributionZipAndExtractSelectedJars by tasks.registering {
    dependsOn(deleteLibrariesFromLibFolder)
    val ideaDownloadDir = file("$downloadDir/idea-$ideaVersion")
    val locallyDownloadedIdeaZipFile by extra { file("$ideaDownloadDir/ideaIC.zip") }
    val chosenJars by extra { setOf(
            "util",
            "util_rt",
            "idea_rt",
            "app"
        )
    }

    doLast {
        if(!locallyDownloadedIdeaZipFile.exists()) {
            ideaArtifactsResolver.downloadTo(ideaArtifactsResolver.IDEA_IC_ZIP, locallyDownloadedIdeaZipFile)
        }
        copy {
            from(zipTree(locallyDownloadedIdeaZipFile))

            setIncludes(chosenJars.map { "lib/$it.jar" }.toSet())

            includeEmptyDirs = false

            into(libDir)

// flatten the files
            eachFile {
                this.relativePath = RelativePath(true, this.name)
            }
        }
    }
}

val extractSelectedFilesFromIdeaJars by tasks.registering {
    dependsOn(downloadIdeaDistributionZipAndExtractSelectedJars)

    val packages by extra {
        /*new PackageListFromManifest("META-INF/MANIFEST.MF"),*/
        PackageListFromSimpleFile(file("referencedPackages.txt").path).pathsToInclude
    }
    val extractDir by extra { file("$downloadDir/dependencies") }

    doLast {
        val chosenJars: Set<String> by downloadIdeaDistributionZipAndExtractSelectedJars.get().extra
        for (library in chosenJars) {
            copy {
                from(zipTree("$libDir/$library.jar"))
                setIncludes(packages)
                includeEmptyDirs = false
                into(extractDir)
            }
            file("$libDir/$library.jar").delete()
        }
    }
}

val createIdeDependenciesJar by tasks.registering(Jar::class) {
    dependsOn(extractSelectedFilesFromIdeaJars)
    dependsOn(downloadKotlinLibraries)

    val extractDir: File by extractSelectedFilesFromIdeaJars.get().extra

    from(extractDir)
    destinationDirectory.set(libDir)
    archiveFileName.set("ide-dependencies.jar")

    manifest {
        attributes(mapOf("Built-By" to "JetBrains",
                "Implementation-Vendor" to "JetBrains",
                "Implementation-Version" to "1.0",
                "Implementation-Title" to "ide-dependencies"))
    }

    doLast {
        extractDir.deleteRecursively()
    }
}

val downloadKotlinLibraries by tasks.registering(Copy::class) {
    mustRunAfter(deleteLibrariesFromLibFolder)
    from(kotlinLibraries)
    from(kotlinSources)
    from(kotlinxLibraries)
    into(libDir)
    rename("kotlin-(allopen|noarg|sam-with-receiver)-compiler-plugin-.*", "$1-compiler-plugin.jar")
    rename("(kotlin-.*)-\\Q$bundledKotlinVersion\\E(-sources)?\\.jar", "$1$2.jar")
    rename("(kotlinx-coroutines-\\w+)-.*", "$1.jar")
}

val downloadIdeaAndKotlinCompilerSources by tasks.registering {
    val locallyDownloadedKotlinCompilerSourcesFile by extra { file("$downloadDir/kotlin-compiler-sources.jar") }
    val locallyDownloadedIdeaSourcesFile by extra { file("$downloadDir/idea-sdk-sources.jar") }

    doLast {
        if(!locallyDownloadedKotlinCompilerSourcesFile.exists()) {
            //TODO can we get the sources from somewhere?
            //tcArtifactsResolver.downloadTo(tcArtifactsResolver.KOTLIN_COMPILER_SOURCES_JAR, locallyDownloadedKotlinCompilerSourcesFile)
        }
        if(!locallyDownloadedIdeaSourcesFile.exists()) {
            ideaArtifactsResolver.downloadTo(ideaArtifactsResolver.IDEA_IC_SOURCES_JAR, locallyDownloadedIdeaSourcesFile)
        }
    }
}

val repackageIdeaAndKotlinCompilerSources by tasks.registering(Zip::class) {
    dependsOn(downloadIdeaAndKotlinCompilerSources)

    val locallyDownloadedKotlinCompilerSourcesFile: File by downloadIdeaAndKotlinCompilerSources.get().extra
    val locallyDownloadedIdeaSourcesFile: File by downloadIdeaAndKotlinCompilerSources.get().extra

    from(zipTree(locallyDownloadedKotlinCompilerSourcesFile))
    from(zipTree(locallyDownloadedIdeaSourcesFile))

    destinationDirectory.set(libDir)
    archiveFileName.set("kotlin-compiler-sources.jar")
}

val downloadBundled by tasks.registering {
    if (localTCArtifacts) {
        dependsOn(extractPackagesFromPlugin,
                extractPackagesFromKTCompiler,
                createIdeDependenciesJar,
                downloadKotlinLibraries)
    } else {
        dependsOn(extractPackagesFromPlugin,
                extractPackagesFromKTCompiler,
                createIdeDependenciesJar,
                downloadKotlinLibraries)
    }

    if (!ignoreSources) {
        dependsOn(repackageIdeaAndKotlinCompilerSources)
    }
}

val getBundled by tasks.registering {
    dependsOn(downloadTestData, downloadTestFrameworkDependencies, downloadBundled)
}
