/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.sdk.kotlin.gradle.kmp

import org.gradle.api.Project
import org.gradle.testfixtures.ProjectBuilder
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WasmJsOptInTest {
    private val root: File = Files.createTempDirectory("kmp-conventions-test").toFile()

    @AfterTest
    fun cleanup() {
        root.deleteRecursively()
    }

    private fun projectDir(path: String, vararg dirs: String, gradleProperties: String? = null): File =
        File(root, path).also { dir ->
            dirs.forEach { File(dir, it).mkdirs() }
            dir.mkdirs()
            gradleProperties?.let { File(dir, "gradle.properties").writeText(it) }
        }

    private fun project(dir: File, parent: Project? = null): Project =
        ProjectBuilder.builder().withProjectDir(dir).withName(dir.name).apply { parent?.let(::withParent) }.build()

    @Test
    fun `a common project has no wasmJs target unless it opts in`() {
        assertFalse(project(projectDir("a", "common")).hasWasmJs)
        assertFalse(project(projectDir("b", "jvm", "native")).hasWasmJs)
    }

    @Test
    fun `a wasmJs or nativeAndWeb source directory opts in`() {
        assertTrue(project(projectDir("a", "common", "wasmJs")).hasWasmJs)
        assertTrue(project(projectDir("b", "common", "nativeAndWeb")).hasWasmJs)
    }

    @Test
    fun `the project's own gradle properties opt in`() {
        assertTrue(project(projectDir("a", "common", gradleProperties = "aws.kotlin.wasmJs=true\n")).hasWasmJs)
        assertTrue(project(projectDir("c", "generated-src", gradleProperties = "aws.kotlin.wasmJs = true  \n")).hasWasmJs)
        assertFalse(project(projectDir("b", "common", gradleProperties = "aws.kotlin.wasmJs=yes\n")).hasWasmJs)
        assertFalse(project(projectDir("d", "common", gradleProperties = "aws.kotlin.wasmJs=false\n")).hasWasmJs)
    }

    @Test
    fun `only a value other than true or false is warned about`() {
        assertFalse(isIgnoredWasmJsOptIn(null))
        assertFalse(isIgnoredWasmJsOptIn("true"))
        assertFalse(isIgnoredWasmJsOptIn("false"))
        assertTrue(isIgnoredWasmJsOptIn("yes"))
        assertTrue(isIgnoredWasmJsOptIn("FALSE"))
        assertTrue(isIgnoredWasmJsOptIn(""))
    }

    @Test
    fun `opting out does not remove the target from a wasmJs source directory`() {
        assertTrue(project(projectDir("a", "common", "wasmJs", gradleProperties = "aws.kotlin.wasmJs=false\n")).hasWasmJs)
    }

    @Test
    fun `the opt-in is not inherited by child projects or read from extra properties`() {
        // ProjectBuilder does not load gradle.properties into project properties, so model inheritance with an extra
        // property on the parent, which child projects do see.
        val parent = project(projectDir("parent", "common", gradleProperties = "aws.kotlin.wasmJs=true\n"))
        parent.extensions.extraProperties.set("aws.kotlin.wasmJs", "true")
        val child = project(projectDir("parent/child", "common"), parent)
        val container = project(projectDir("parent/container"), parent)

        assertTrue(parent.hasWasmJs)
        assertTrue(child.findProperty("aws.kotlin.wasmJs") == "true")
        assertFalse(child.hasWasmJs)
        assertFalse(container.hasWasmJs)
        assertFalse(container.needsKmpConfigured)
    }

    @Test
    fun `the opt-in without common sources does not configure KMP`() {
        val container = project(projectDir("container", gradleProperties = "aws.kotlin.wasmJs=true\n"))
        assertFalse(container.hasWasmJs)
        assertFalse(container.needsKmpConfigured)
    }
}
