import com.intellij.buildsupport.dependencies.PackageListFromSimpleFile
import com.intellij.buildsupport.resolve.http.HttpArtifact
import com.intellij.buildsupport.resolve.http.HttpArtifactsResolver
import com.intellij.buildsupport.resolve.http.idea.IntellijIdeaArtifactsResolver
import com.intellij.buildsupport.utils.FileUtils
import org.objectweb.asm.ClassReader
import org.objectweb.asm.ClassVisitor
import org.objectweb.asm.ClassWriter
import org.objectweb.asm.Label
import org.objectweb.asm.MethodVisitor
import org.objectweb.asm.Opcodes
import java.nio.file.FileSystems
import java.nio.file.Files

buildscript {
    repositories {
        mavenCentral()
    }
    dependencies {
        classpath("org.ow2.asm:asm:9.8")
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

val kotlinCompilerVersion: String = project.findProperty("kotlinCompilerVersion") as String? ?: "1.8.10"
val kotlinxVersion: String = project.findProperty("kolinxVersion") as String? ?: "1.6.4"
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

dependencies {
    testFrameworkDependencies("com.google.code.gson:gson:2.3.1")
    kotlinxLibraries("org.jetbrains.kotlinx:kotlinx-coroutines-core:$kotlinxVersion") { isTransitive = false }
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
                    "Kotlin/kotlinc/lib/kotlin-compiler.jar",
                    "Kotlin/kotlinc/lib/kotlin-stdlib.jar",
                    "Kotlin/kotlinc/lib/kotlin-reflect.jar",
                    "Kotlin/kotlinc/lib/kotlin-script-runtime.jar",
                    "Kotlin/kotlinc/lib/kotlin-scripting-compiler.jar",
                    "Kotlin/kotlinc/lib/kotlin-scripting-common.jar",
                    "Kotlin/kotlinc/lib/kotlin-scripting-jvm.jar",
                    "Kotlin/kotlinc/lib/kotlin-scripting-compiler-impl.jar",
                    "Kotlin/kotlinc/lib/kotlin-jdk-annotations.jar",
                    "Kotlin/kotlinc/lib/kotlin-stdlib-sources.jar",
                    "Kotlin/kotlinc/lib/allopen-compiler-plugin.jar",
                    "Kotlin/kotlinc/lib/noarg-compiler-plugin.jar",
                    "Kotlin/kotlinc/lib/sam-with-receiver-compiler-plugin.jar",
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
    dependsOn(downloadKotlinxLibraries)

    from(zipTree("$libDir/kotlin-plugin.jar"))
    destinationDirectory.set(libDir)
    archiveFileName.set("kotlin-plugin-parts.jar")
    include("**")
    exclude("com/intellij/util/**")

    doLast {
        file("$libDir/kotlin-plugin.jar").delete()
    }
}

// The bundled compiler rejects Java 25 and later: JavaVersion.parse() has a hardcoded upper bound of 25,
// and Eclipse 2026-12 runs on Java 25. Raise the bound in the bytecode.
fun raiseJavaVersionLimit(jar: File) {
    FileSystems.newFileSystem(jar.toPath(), null as ClassLoader?).use { zip ->
        val classFile = zip.getPath("com/intellij/util/lang/JavaVersion.class")
        val reader = ClassReader(Files.readAllBytes(classFile))
        val writer = ClassWriter(reader, 0)
        var patched = 0
        reader.accept(object : ClassVisitor(Opcodes.ASM9, writer) {
            override fun visitMethod(access: Int, name: String, descriptor: String,
                                     signature: String?, exceptions: Array<out String>?): MethodVisitor {
                val method = super.visitMethod(access, name, descriptor, signature, exceptions)
                if (name != "parse") return method

                return object : MethodVisitor(Opcodes.ASM9, method) {
                    override fun visitIntInsn(opcode: Int, operand: Int) {
                        if (opcode == Opcodes.BIPUSH && operand == 25) {
                            patched++
                            super.visitIntInsn(opcode, 100)
                        } else {
                            super.visitIntInsn(opcode, operand)
                        }
                    }
                }
            }
        }, 0)
        check(patched == 2) { "Expected 2 version limits in JavaVersion.parse(), found $patched" }
        Files.write(classFile, writer.toByteArray())
    }
}

/**
 * VersionSpecificBehaviorKt.isKotlin1Dot4OrLater() checks for `major == 1 && minor >= 4`, so the compiler fails to
 * parse *.kotlin_module files of libraries compiled with Kotlin 2.x. The method is replaced with a proper comparison.
 */
fun supportKotlin2ModuleFiles(jar: File) {
    FileSystems.newFileSystem(jar.toPath(), null as ClassLoader?).use { zip ->
        val classFile = zip.getPath("org/jetbrains/kotlin/metadata/deserialization/VersionSpecificBehaviorKt.class")
        val reader = ClassReader(Files.readAllBytes(classFile))
        val writer = ClassWriter(reader, ClassWriter.COMPUTE_MAXS or ClassWriter.COMPUTE_FRAMES)
        val version = "org/jetbrains/kotlin/metadata/deserialization/BinaryVersion"
        var patched = 0
        reader.accept(object : ClassVisitor(Opcodes.ASM9, writer) {
            override fun visitMethod(access: Int, name: String, descriptor: String,
                                     signature: String?, exceptions: Array<out String>?): MethodVisitor? {
                val method = super.visitMethod(access, name, descriptor, signature, exceptions)
                if (name != "isKotlin1Dot4OrLater") return method

                // return major * 100 + minor >= 104
                patched++
                val older = Label()
                with(method) {
                    visitCode()
                    visitVarInsn(Opcodes.ALOAD, 0)
                    visitMethodInsn(Opcodes.INVOKEVIRTUAL, version, "getMajor", "()I", false)
                    visitIntInsn(Opcodes.BIPUSH, 100)
                    visitInsn(Opcodes.IMUL)
                    visitVarInsn(Opcodes.ALOAD, 0)
                    visitMethodInsn(Opcodes.INVOKEVIRTUAL, version, "getMinor", "()I", false)
                    visitInsn(Opcodes.IADD)
                    visitIntInsn(Opcodes.BIPUSH, 104)
                    visitJumpInsn(Opcodes.IF_ICMPLT, older)
                    visitInsn(Opcodes.ICONST_1)
                    visitInsn(Opcodes.IRETURN)
                    visitLabel(older)
                    visitInsn(Opcodes.ICONST_0)
                    visitInsn(Opcodes.IRETURN)
                    visitMaxs(0, 0)
                    visitEnd()
                }
                return null
            }
        }, 0)
        check(patched == 1) { "Expected 1 isKotlin1Dot4OrLater() method, found $patched" }
        Files.write(classFile, writer.toByteArray())
    }
}

val extractPackagesFromKTCompiler by tasks.registering(Jar::class) {
    dependsOn(downloadKotlinCompilerPluginAndExtractSelectedJars)
    dependsOn(downloadKotlinxLibraries)

    from(zipTree("$libDir/kotlin-compiler.jar"))
    destinationDirectory.set(libDir)
    archiveFileName.set("kotlin-compiler-tmp.jar")
    include("**")
    exclude("com/intellij/openapi/util/text/**")
    exclude("com/intellij/util/containers/MultiMap*")

    doLast {
        file("$libDir/kotlin-compiler.jar").delete()
        file("$libDir/kotlin-compiler-tmp.jar").renameTo(file("$libDir/kotlin-compiler.jar"))
        raiseJavaVersionLimit(file("$libDir/kotlin-compiler.jar"))
        supportKotlin2ModuleFiles(file("$libDir/kotlin-compiler.jar"))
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
    dependsOn(downloadKotlinxLibraries)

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

val downloadKotlinxLibraries by tasks.registering(Copy::class) {
    mustRunAfter(deleteLibrariesFromLibFolder)
    from(kotlinxLibraries)
    into(libDir)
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
                downloadKotlinxLibraries)
    } else {
        dependsOn(extractPackagesFromPlugin,
                extractPackagesFromKTCompiler,
                createIdeDependenciesJar,
                downloadKotlinxLibraries)
    }

    if (!ignoreSources) {
        dependsOn(repackageIdeaAndKotlinCompilerSources)
    }
}

val getBundled by tasks.registering {
    dependsOn(downloadTestData, downloadTestFrameworkDependencies, downloadBundled)
}
