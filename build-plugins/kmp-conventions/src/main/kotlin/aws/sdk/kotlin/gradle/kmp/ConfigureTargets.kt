/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.sdk.kotlin.gradle.kmp

import aws.sdk.kotlin.gradle.util.prop
import org.gradle.api.Project
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.kotlin.dsl.named
import org.jetbrains.kotlin.gradle.ExperimentalKotlinGradlePluginApi
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTargetWithHostTests
import org.jetbrains.kotlin.gradle.plugin.mpp.KotlinNativeTargetWithSimulatorTests
import org.jetbrains.kotlin.gradle.plugin.mpp.TestExecutable
import org.jetbrains.kotlin.konan.target.Family
import org.jetbrains.kotlin.konan.target.HostManager
import org.jetbrains.kotlin.konan.target.KonanTarget
import java.io.File
import java.util.Properties

internal fun <T> Project.tryGetClass(className: String): Class<T>? {
    val classLoader = buildscript.classLoader
    return try {
        @Suppress("UNCHECKED_CAST")
        Class.forName(className, false, classLoader) as Class<T>
    } catch (e: ClassNotFoundException) {
        null
    }
}

val Project.files: Array<File> get() = project.projectDir.listFiles() ?: emptyArray()

val Project.hasCommon: Boolean get() = files.any {
    // FIXME - this is somewhat specific to aws-sdk-kotlin to consider "generated-src" a common sourceSet root
    it.name == "common" || it.name == "generated-src"
}

// always configured with common
val Project.hasJvm: Boolean get() = hasCommon || hasJvmAndNative || files.any { it.name == "jvm" }
val Project.hasNative: Boolean get() = hasCommon || hasJvmAndNative || hasNativeAndWeb || files.any { it.name == "native" }
val Project.hasJs: Boolean get() = hasCommon || files.any { it.name == "js" }
val Project.hasJvmAndNative: Boolean get() = hasCommon || files.any { it.name == "jvmAndNative" }

// With `aws.kotlin.wasm=true`, a project gets the wasmJs target if it has a `wasmJs/` or `nativeAndWeb/` source directory,
// or `common/` (or `generated-src/`) sources and `aws.kotlin.wasmJs=true` in its OWN gradle.properties. Not every
// module can target Wasm (modules whose common code uses the CRT, which has no wasmJs variant, cannot), so the
// per-module setting is not read from a parent's gradle.properties (or the root's, for any module but the root), nor
// from command-line, environment or local properties, any of which would turn it on for every module (including
// container projects with no sources). A project that opts in needs every project it depends on to have the target
// too. A `wasmJs/` or `nativeAndWeb/` directory always gives the target; `aws.kotlin.wasmJs=false` does not remove it.
val Project.hasWasmJs: Boolean get() =
    hasNativeAndWeb || files.any { it.name == "wasmJs" } || (hasCommon && ownGradleProperty(WASM_JS_OPT_IN_PROPERTY) == "true")

const val WASM_JS_OPT_IN_PROPERTY = "aws.kotlin.wasmJs"

/** True when a per-module wasmJs setting is present but neither "true" nor the explicit default "false". */
internal fun isIgnoredWasmJsOptIn(value: String?): Boolean = value != null && value != "true" && value != "false"

private fun Project.ownGradleProperty(name: String): String? {
    val file = File(projectDir, "gradle.properties")
    if (!file.isFile) return null
    return Properties().apply { file.inputStream().use(::load) }.getProperty(name)?.trim()
}

/** Code shared by native and web (wasmJs today, js later) targets; only for modules with a nativeAndWeb/ folder. */
val Project.hasNativeAndWeb: Boolean get() = files.any { it.name == "nativeAndWeb" }

// less frequent, more explicit targets
val Project.hasDesktop: Boolean get() = hasNative || files.any { it.name == "desktop" }
val Project.hasLinux: Boolean get() = hasNative || hasJvmAndNative || files.any { it.name == "linux" }
val Project.hasApple: Boolean get() = hasNative || hasJvmAndNative || files.any { it.name == "apple" }
val Project.hasWindows: Boolean get() = hasNative || files.any { it.name == "windows" }
val Project.hasPosix: Boolean get() = hasNative || hasJvmAndNative || files.any { it.name == "posix" }

/**
 * Test if a project follows the convention and needs configured for KMP (used in handful of spots where we have a
 * subproject that is just a container for other projects but isn't a KMP project itself).
 */
val Project.needsKmpConfigured: Boolean get() = hasCommon || hasJvm || hasNative || hasJs || hasJvmAndNative || hasWasmJs || hasNativeAndWeb || hasDesktop || hasLinux || hasApple || hasWindows || hasPosix

@OptIn(ExperimentalKotlinGradlePluginApi::class)
fun Project.configureKmpTargets() {
    val kmpExtensionClass =
        tryGetClass<KotlinMultiplatformExtension>("org.jetbrains.kotlin.gradle.dsl.KotlinMultiplatformExtension")

    if (kmpExtensionClass == null) {
        logger.info("$name: skipping KMP configuration for multiplatform; plugin has not been applied")
        return
    }

    pluginManager.withPlugin("kotlin-multiplatform") {
        val kmpExt = extensions.findByType(kmpExtensionClass)
        if (kmpExt == null) {
            logger.info("$name: skipping KMP configuration because multiplatform plugin has not been configured properly")
            return@withPlugin
        }

        // extend the default KMP target hierarchy
        // this does not actually enable the targets, just their relationships
        // see https://kotlinlang.org/docs/multiplatform-hierarchy.html#see-the-full-hierarchy-template
        kmpExt.applyDefaultHierarchyTemplate {
            if (hasJvmAndNative) {
                common {
                    group("jvmAndNative") {
                        withJvm()
                        withNative()
                    }
                }
            }

            if (hasNativeAndWeb) {
                common {
                    // nest the template's native and web groups so nativeMain and webMain depend on nativeAndWebMain
                    group("nativeAndWeb") {
                        group("native")
                        group("web")
                    }
                }
            }

            if (hasWindows) {
                common {
                    group("native") {
                        group("windows") {
                            withMingw()
                        }
                    }
                }
            }

            if (hasDesktop) {
                common {
                    group("native") {
                        group("desktop") {
                            withLinux()
                            withMingw()
                            withMacos()
                        }
                    }
                }
            }

            if (hasPosix) {
                common {
                    group("native") {
                        // Linux and Apple but NOT Mingw/Windows. Nest the template's linux and apple groups so
                        // linuxMain and appleMain depend on posixMain.
                        group("posix") {
                            group("linux")
                            group("apple")
                        }
                    }
                }
            }
        }

        // enable the targets
        configureCommon()

        if (hasJvm && JVM_ENABLED) {
            configureJvm()
        }

        // FIXME Configure JS

        if (WASM_ENABLED && hasWasmJs) {
            configureWasmJs()
        } else if (WASM_ENABLED && isIgnoredWasmJsOptIn(ownGradleProperty(WASM_JS_OPT_IN_PROPERTY))) {
            logger.warn(
                "$path: ignoring $WASM_JS_OPT_IN_PROPERTY; it must be exactly \"true\" and the project needs a common " +
                    "(or generated-src) source directory",
            )
        }

        if (NATIVE_ENABLED) {
            if ((hasApple || hasDesktop) && (HostManager.hostIsMac || NATIVE_ENABLE_ALL_TARGETS)) {
                kmpExt.apply { configureApple() }
            }
            if ((hasWindows || hasDesktop) && (HostManager.hostIsMingw || NATIVE_ENABLE_ALL_TARGETS)) {
                kmpExt.apply { configureWindows() }
            }
            if ((hasLinux || hasDesktop) && (HostManager.hostIsLinux || NATIVE_ENABLE_ALL_TARGETS)) {
                kmpExt.apply { configureLinux() }
            }
        }

        kmpExt.configureSourceSetsConvention()
        kmpExt.skipLinkingUnrunnableTests()
    }
}

/**
 * Kotlin/Native tests run only on a compatible host (e.g. `macosX64Test` and `iosX64Test` are skipped on Apple
 * silicon), but `check` still links their test executables. Skip those link tasks unless one is requested by name,
 * keeping test compilation.
 */
internal fun KotlinMultiplatformExtension.skipLinkingUnrunnableTests() {
    val requestedTasks = project.gradle.startParameter.taskNames.map { it.substringAfterLast(':') }.toSet()
    targets.withType(KotlinNativeTarget::class.java).configureEach {
        val testKind = when (this) {
            is KotlinNativeTargetWithSimulatorTests -> NativeTestKind.SIMULATOR
            is KotlinNativeTargetWithHostTests -> NativeTestKind.HOST
            else -> return@configureEach
        }
        if (!canRunNativeTests(konanTarget, testKind, HostManager.host)) {
            binaries.withType(TestExecutable::class.java).configureEach {
                linkTaskProvider.configure {
                    val requested = name in requestedTasks
                    onlyIf("test executable can't run on this host and wasn't requested") { requested }
                }
            }
        }
    }
}

internal enum class NativeTestKind { HOST, SIMULATOR }

/**
 * Mirrors the Kotlin Gradle plugin's rule for enabling native test tasks: host tests run only on the target itself,
 * simulator tests only on a macOS host of the same architecture.
 */
internal fun canRunNativeTests(target: KonanTarget, kind: NativeTestKind, host: KonanTarget): Boolean = when (kind) {
    NativeTestKind.HOST -> target == host
    NativeTestKind.SIMULATOR -> host.family == Family.OSX && host.architecture == target.architecture
}

fun Project.configureCommon() {
    kotlin {
        sourceSets.named("commonTest") {
            dependencies {
                implementation(kotlin("test"))
                implementation(kotlin("test-annotations-common"))
            }
        }
    }
}

fun Project.configureJvm() {
    kotlin {
        jvm()

        sourceSets.named("jvmTest") {
            dependencies {
                implementation(kotlin("test-junit5"))
            }
        }
    }

    tasks.named<Test>("jvmTest") {
        testLogging {
            events("passed", "skipped", "failed")
            showStandardStreams = true
            showStackTraces = true
            showExceptions = true
            exceptionFormat = TestExceptionFormat.FULL
        }
        useJUnitPlatform()
    }
}

@OptIn(ExperimentalWasmDsl::class)
fun Project.configureWasmJs() {
    kotlin {
        wasmJs {
            nodejs()
        }
    }
}

fun Project.configureLinux() {
    kotlin {
        linuxX64()
        linuxArm64() // FIXME - Okio missing arm64 target support. Added as experimental in https://square.github.io/okio/changelog/#version-360
    }
}

/**
 * Dummy configuration for projects which need to declare Linux but not actually use them.
 * This is useful for projects that do not have any native targets but still need to be a KMP build (Dokka in particular).
 */
fun Project.configureDummyLinux() {
    kotlin {
        linuxX64 {
            // FIXME enable tests once the target is fully implemented
            tasks.named("linuxX64Test") {
                enabled = false
            }
        }
    }
}

fun Project.configureApple() {
    kotlin {
        configureMacos()
        iosSimulatorArm64()
        iosArm64()
        iosX64()
    }
}

fun Project.configureMacos() {
    kotlin {
        macosX64()
        macosArm64()
    }
}

fun Project.configureWindows() {
    kotlin {
        mingwX64()
    }
}

fun KotlinMultiplatformExtension.configureSourceSetsConvention() {
    sourceSets.all {
        val srcDir = if (name.endsWith("Main")) "src" else "test"
        val resourcesPrefix = if (name.endsWith("Test")) "test-" else ""
        // the name is always the platform followed by a suffix of either "Main" or "Test" (e.g. jvmMain, commonTest, etc)
        val platform = name.dropLast(4)

        this.kotlin.srcDir("$platform/$srcDir")
        resources.srcDir("$platform/${resourcesPrefix}resources")
        languageSettings.progressiveMode = true
    }
}

val Project.JVM_ENABLED get() = prop("aws.kotlin.jvm")?.let { it == "true" } ?: true
val Project.NATIVE_ENABLED get() = prop("aws.kotlin.native")?.let { it == "true" } ?: true
val Project.NATIVE_ENABLE_ALL_TARGETS get() = prop("aws.kotlin.native.enableAllTargets")?.let { it == "true" } ?: false
val Project.WASM_ENABLED get() = prop("aws.kotlin.wasm")?.let { it == "true" } ?: false
