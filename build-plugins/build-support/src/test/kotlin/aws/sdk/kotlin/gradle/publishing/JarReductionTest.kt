/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */
package aws.sdk.kotlin.gradle.publishing

import org.gradle.api.Project
import org.gradle.api.internal.component.SoftwareComponentInternal
import org.gradle.api.internal.project.ProjectInternal
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.kotlin.dsl.apply
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.create
import org.gradle.testfixtures.ProjectBuilder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JarReductionTest {
    private fun javaProject(configure: Project.() -> Unit): Pair<Project, Project> {
        val root = ProjectBuilder.builder().withName("root").build()
        val sub = ProjectBuilder.builder().withName("codegen").withParent(root).build()
        sub.file("src/main/java/Foo.java").apply {
            parentFile.mkdirs()
            writeText("public class Foo {}")
        }

        root.configure()
        sub.apply(plugin = "java-library")
        sub.apply(plugin = "maven-publish")
        sub.extensions.configure<PublishingExtension> {
            publications.create<MavenPublication>("codegen") {
                from(sub.components.getByName("java"))
            }
        }
        (sub as ProjectInternal).evaluate()
        return root to sub
    }

    @Test
    fun `java publication contains only the reduced JAR`() {
        val (root, sub) = javaProject { configureJarReduction() }

        val reducedJar = sub.layout.buildDirectory.file("proguard/codegen.jar").get().asFile
        val usages = (sub.components.getByName("java") as SoftwareComponentInternal).usages
        assertEquals(setOf("apiElements-published", "runtimeElements-published"), usages.map { it.name }.toSet())
        usages.forEach { usage ->
            assertEquals(listOf(reducedJar), usage.artifacts.map { it.file }, "artifacts of ${usage.name}")
        }

        // Builds that depend on this project still consume the full-size JAR
        val fullJar = sub.layout.buildDirectory.file("libs/codegen.jar").get().asFile
        listOf("apiElements", "runtimeElements").forEach { name ->
            assertTrue(sub.configurations.getByName(name).outgoing.artifacts.files.contains(fullJar), name)
        }

        assertNull(root.tasks.findByName("replaceMavenLocalFullSizeJars"))
        assertNull(root.tasks.findByName("replaceTestLocalFullSizeJars"))
    }

    @Test
    fun `deprecated overload publishes the reduced JAR with the optimized classifier`() {
        val (root, sub) = javaProject {
            @Suppress("DEPRECATION")
            configureJarReduction("aws/sdk/kotlin")
        }

        val publication = sub.extensions.getByType(PublishingExtension::class.java).publications.getByName("codegen") as MavenPublication
        assertEquals(setOf(null, "optimized"), publication.artifacts.map { it.classifier }.toSet())

        val usages = (sub.components.getByName("java") as SoftwareComponentInternal).usages
        assertEquals(setOf("apiElements", "runtimeElements"), usages.map { it.name }.toSet())

        assertNotNull(root.tasks.findByName("replaceMavenLocalFullSizeJars"))
        assertNotNull(root.tasks.findByName("replaceTestLocalFullSizeJars"))
    }
}
