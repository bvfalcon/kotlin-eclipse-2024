package org.jetbrains.kotlin.core.preferences

import org.jetbrains.kotlin.config.*

private enum class CompilerFlagsMapping(val flag: String, vararg val alternativeFlags: String) : (List<String>) -> Pair<AnalysisFlag<*>, *>? {
    JVM_DEFAULT("-jvm-default") {
        override fun invoke(value: List<String>): Pair<AnalysisFlag<*>, *>? =
            value.singleOrNull()?.let(JvmDefaultMode::fromStringOrNull)?.let { JvmAnalysisFlags.jvmDefaultMode to it }
    },
    OLD_JVM_DEFAULT("-Xjvm-default") {
        override fun invoke(value: List<String>): Pair<AnalysisFlag<*>, *>? =
            value.singleOrNull()?.let(JvmDefaultMode::fromStringOrNullOld)?.let { JvmAnalysisFlags.jvmDefaultMode to it }
    },
    OPT_IN("-opt-in", "-Xopt-in") {
        override fun invoke(value: List<String>): Pair<AnalysisFlag<*>, *>? {
            if (value.isEmpty()) return null
            return AnalysisFlags.optIn to value
        }
    };

    companion object {
        fun flagByString(flag: String) = values().firstOrNull { it.flag == flag || flag in it.alternativeFlags }
    }
}

private val KotlinProperties.analyzerCompilerFlags: Map<AnalysisFlag<*>, Any?>
    get() = compilerFlags?.split("\\s+".toRegex())?.mapNotNull { flagString ->
        flagString.split("=", limit = 2).takeIf { it.size == 2 }
    }?.groupBy( { (key) ->
        key
    }, { (_, value) ->
        value
    })?.mapNotNull { (key, value) ->
        CompilerFlagsMapping.flagByString(key)?.invoke(value)
    }.orEmpty().toMap()

/**
 * Libraries may be compiled with a newer Kotlin than the bundled one. Without this flag every usage of
 * such a library (including the project's own kotlin-stdlib) is reported as an error.
 */
val defaultAnalysisFlags: Map<AnalysisFlag<*>, Any?> = mapOf(
    AnalysisFlags.skipMetadataVersionCheck to true,
    // Classes compiled with an experimental language version are marked as pre-release
    AnalysisFlags.skipPrereleaseCheck to true
)

/** The editor is based on the K1 frontend, and this is the latest language version K1 supports. */
private val latestEditorLanguageVersion = LanguageVersion.KOTLIN_1_9

/** Makes the whole standard library visible, including the declarations which appeared after [latestEditorLanguageVersion]. */
private val latestApiVersion = ApiVersion.createByLanguageVersion(LanguageVersion.values().last())

/** Settings for the code which doesn't belong to any project. */
val defaultLanguageVersionSettings: LanguageVersionSettings =
    LanguageVersionSettingsImpl(latestEditorLanguageVersion, latestApiVersion, defaultAnalysisFlags)

/** Settings of the editor. The compiler gets [KotlinProperties.languageVersion] and [KotlinProperties.apiVersion] as they are. */
val KotlinProperties.languageVersionSettings: LanguageVersionSettings
    get() = LanguageVersionSettingsImpl(
        minOf(languageVersion, latestEditorLanguageVersion),
        // The API version is the same as the language version, unless it's restricted explicitly
        apiVersion.takeIf { it < ApiVersion.createByLanguageVersion(languageVersion) } ?: latestApiVersion,
        defaultAnalysisFlags + analyzerCompilerFlags
    )
