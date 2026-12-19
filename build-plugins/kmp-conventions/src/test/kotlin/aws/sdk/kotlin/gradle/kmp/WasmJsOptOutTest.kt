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

class WasmJsOptOutTest {
    private val root: File = Files.createTempDirectory("kmp-conventions-test").toFile()

    @AfterTest
    fun cleanup() {
        root.deleteRecursively()
    }

    private fun projectDir(path: String, vararg dirs: String, gradleProperties: String? = null): File = File(root, path).also { dir ->
        dirs.forEach { File(dir, it).mkdirs() }
        dir.mkdirs()
        gradleProperties?.let { File(dir, "gradle.properties").writeText(it) }
    }

    private fun project(dir: File, parent: Project? = null): Project = ProjectBuilder.builder().withProjectDir(dir).withName(dir.name).apply { parent?.let(::withParent) }.build()

    @Test
    fun `a project with common, wasmJs or nativeAndWeb sources gets the wasmJs target`() {
        assertTrue(project(projectDir("a", "common")).hasWasmJs)
        assertTrue(project(projectDir("b", "generated-src")).hasWasmJs)
        assertTrue(project(projectDir("c", "wasmJs")).hasWasmJs)
        assertTrue(project(projectDir("d", "nativeAndWeb")).hasWasmJs)
    }

    @Test
    fun `a project without those sources does not get the wasmJs target`() {
        assertFalse(project(projectDir("a", "jvm", "native")).hasWasmJs)
        val container = project(projectDir("container"))
        assertFalse(container.hasWasmJs)
        assertFalse(container.needsKmpConfigured)
    }

    @Test
    fun `the project's own gradle properties opt out`() {
        assertFalse(project(projectDir("a", "common", gradleProperties = "aws.kotlin.wasmJs=false\n")).hasWasmJs)
        assertFalse(project(projectDir("b", "common", "wasmJs", gradleProperties = "aws.kotlin.wasmJs = false  \n")).hasWasmJs)
        assertTrue(project(projectDir("c", "common", gradleProperties = "aws.kotlin.wasmJs=true\n")).hasWasmJs)
        assertTrue(project(projectDir("d", "common", gradleProperties = "aws.kotlin.wasmJs=no\n")).hasWasmJs)
    }

    @Test
    fun `opting out a wasmJs-only project still configures KMP`() {
        val project = project(projectDir("a", "wasmJs", gradleProperties = "aws.kotlin.wasmJs=false\n"))
        assertFalse(project.hasWasmJs)
        assertTrue(project.needsKmpConfigured)
    }

    @Test
    fun `only a value other than true or false is warned about`() {
        assertFalse(isInvalidWasmJsSetting(null))
        assertFalse(isInvalidWasmJsSetting("true"))
        assertFalse(isInvalidWasmJsSetting("false"))
        assertTrue(isInvalidWasmJsSetting("no"))
        assertTrue(isInvalidWasmJsSetting("FALSE"))
        assertTrue(isInvalidWasmJsSetting(""))
    }

    @Test
    fun `the opt-out is not inherited by child projects`() {
        // ProjectBuilder does not load gradle.properties into project properties, so model inheritance with an extra
        // property on the parent, which child projects do see.
        val parent = project(projectDir("parent", "common", gradleProperties = "aws.kotlin.wasmJs=false\n"))
        parent.extensions.extraProperties.set("aws.kotlin.wasmJs", "false")
        val child = project(projectDir("parent/child", "common"), parent)

        assertFalse(parent.hasWasmJs)
        assertTrue(child.findProperty("aws.kotlin.wasmJs") == "false")
        assertTrue(child.hasWasmJs)
    }
}
