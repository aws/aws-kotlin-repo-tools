/*
 * Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
 * SPDX-License-Identifier: Apache-2.0
 */

package aws.sdk.kotlin.gradle.publishing

import aws.sdk.kotlin.gradle.util.getOrNull
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.attributes.Attribute
import org.gradle.api.component.AdhocComponentWithVariants
import org.gradle.api.file.RegularFile
import org.gradle.api.provider.Provider
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.bundling.Jar
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.extra
import org.gradle.kotlin.dsl.register
import proguard.gradle.ProGuardTask
import java.io.File

/**
 * Reduces the JVM JAR of each subproject with ProGuard and publishes the reduced JAR alongside the full-size one, with
 * the `optimized` classifier.
 * @param group the Maven group as a path (e.g. `aws/sdk/kotlin`), used to find published JARs in a local repository
 */
@Deprecated(
    "Publishes the reduced JAR next to the full-size JAR. Use configureJarReduction() to publish only the reduced JAR.",
    ReplaceWith("configureJarReduction()"),
)
fun Project.configureJarReduction(group: String): Unit = configureReducedJars(classifierGroup = group)

/**
 * Reduces the JVM JAR of each subproject with ProGuard and publishes the reduced JAR in place of the full-size one.
 * Builds that depend on these subprojects directly, including composite builds, still consume the full-size JAR.
 */
fun Project.configureJarReduction(): Unit = configureReducedJars(classifierGroup = null)

/**
 * @param classifierGroup when set, publish the reduced JAR with the `optimized` classifier and register the tasks that
 * copy it over the published full-size JAR. When null, publish only the reduced JAR.
 */
// TODO: Once no consumer calls configureJarReduction(group), remove it, drop classifierGroup and the
//  replace*FullSizeJars tasks, and fold this into configureJarReduction()
private fun Project.configureReducedJars(classifierGroup: String?) {
    val testLocalJarReplacementTasks = mutableSetOf<Task>()
    val mavenLocalJarReplacementTasks = mutableSetOf<Task>()

    val validateJmodsTask = tasks.register<ValidateJmodsTask>("validateJmods")

    subprojects {
        afterEvaluate {
            // Filter out subprojects
            val jarTask = tasks.findByName("jvmJar") ?: tasks.findByName("jar")
            if (jarTask == null) {
                project.logger.debug("Skipping JAR reduction task configuration for project: ${project.name}. No JAR task found.")
                return@afterEvaluate
            }
            if ((jarTask as Jar).source.isEmpty) {
                project.logger.debug("Skipping JAR reduction task configuration for project: ${project.name}. Empty JAR detected.")
                return@afterEvaluate
            }

            // Configure jar reduction
            val jar = jarTask.archiveFile
            val jarName = jar.get().asFile.name
            val reducedJar = layout.buildDirectory.file("proguard/$jarName")
            val reduceJarSizeTask = tasks.register<ProGuardTask>("reduceJarSize") {
                dependsOn(validateJmodsTask)
                dependsOn(jarTask)
                injars(jar)
                outjars(reducedJar)
                // Provide runtime classpath
                val runtimeClasspath = project.configurations.findByName("jvmRuntimeClasspath") ?: project.configurations.findByName("runtimeClasspath")
                // Skip the Gradle API jar's nested multi-release copies (impldep/META-INF/versions/), whose paths don't
                // match their class names. Most are silenced by dontwarn("org.gradle.internal.impldep.**") below, but
                // some aren't (e.g. org.gradle.process.internal.jvm.JvmProcessSupport in Gradle 9.9.3).
                // A filter that mentions META-INF/versions disables ProGuard's default !META-INF/versions/**.
                libraryjars(
                    mapOf("filter" to "!META-INF/versions/**,!org/gradle/internal/impldep/META-INF/versions/**"),
                    runtimeClasspath,
                )
                // Provide Java runtime
                libraryjars(
                    fileTree("${System.getProperty("java.home")}/jmods") {
                        include("*.jmod")
                    },
                )
                // ProGuard rules
                // TODO: Optimize the classes we keep
                keep("class * { *; }")
                keepattributes("Signature,InnerClasses,EnclosingMethod,MethodParameters,*Annotation*")
                keepparameternames()
                dontoptimize()
                dontnote()

                // Suppress warnings from multi-release JAR classes and Gradle Kotlin DSL internals
                // https://www.guardsquare.com/manual/troubleshooting/troubleshooting#unresolvedclass
                // https://www.guardsquare.com/manual/troubleshooting/troubleshooting#unexpectedclass
                dontwarn("org.gradle.internal.impldep.**")
                dontwarn("module-info")
                dontwarn("org.gradle.kotlin.dsl.**")
            }

            // Configure publication of reduced JAR
            val mavenPublications = extensions
                .findByType(PublishingExtension::class.java)
                ?.publications
                ?.filter { it is MavenPublication }
                ?.takeUnless { it.isEmpty() }
            if (mavenPublications == null) {
                project.logger.debug("Skipping reduced JAR artifact for project: ${project.name}. No Maven publication found.")
                return@afterEvaluate
            }
            val kmpPublication = mavenPublications.any { it.name == "kotlinMultiplatform" }
            val publicationName = if (kmpPublication) "jvm" else mavenPublications.single().name
            if (publicationName !in ALLOWED_PUBLICATION_NAMES || extra.getOrNull<Boolean>(Properties.SKIP_PUBLISHING) == true) {
                project.logger.debug("Skipping reduced JAR artifact for project: ${project.name}. Publication '$publicationName' not allowed.")
                return@afterEvaluate
            }

            if (classifierGroup == null) {
                publishReducedJarOnly(kmpPublication, reducedJar, reduceJarSizeTask)
                return@afterEvaluate
            }

            extensions.configure<PublishingExtension> {
                publications {
                    val publication = findByName(publicationName) as MavenPublication
                    publication.artifact(reduceJarSizeTask) {
                        classifier = "optimized"
                    }
                }
            }

            /**
             * Registers JAR replacement tasks i.e. overwriting reduced JARs into base JARs.
             *
             * Note: We must include the base JAR in our publication or else we have to build our own POM and .module files.
             * The POM and .module files are built in `publishXtoY` tasks if the base JARs are included (`component["java"]` e.g. - the default artifacts)
             */
            fun jarReplacementTask(mavenLocal: Boolean, kmpPublication: Boolean, jarName: String): TaskProvider<Task> {
                val taskName = if (mavenLocal) "replaceMavenLocalFullSizeJar" else "replaceTestLocalFullSizeJar"
                return tasks.register(taskName) {
                    doLast {
                        val suffix = if (kmpPublication) "-jvm" else ""
                        val pathToArtifacts = "$classifierGroup/${project.name}$suffix/${project.version}"
                        val artifactsDir = if (mavenLocal) {
                            "${repositories.mavenLocal().url.path}/$pathToArtifacts"
                        } else {
                            "${testLocalRepo.absolutePath}/$pathToArtifacts"
                        }
                        File(artifactsDir)
                            .listFiles()
                            .filter { it.isFile && it.name.startsWith(jarName) }
                            .forEach { artifact ->
                                val reducedArtifactName = artifact.name.replace(".jar", "-optimized.jar")
                                val reducedArtifact = file("$artifactsDir/$reducedArtifactName")
                                reducedArtifact.copyTo(artifact, overwrite = true)
                                reducedArtifact.delete()
                            }
                    }
                }
            }
            testLocalJarReplacementTasks.add(jarReplacementTask(mavenLocal = false, kmpPublication, jarName).get())
            mavenLocalJarReplacementTasks.add(jarReplacementTask(mavenLocal = true, kmpPublication, jarName).get())
        }
    }

    if (classifierGroup != null) {
        // Root project JAR replacement tasks
        // TODO: Make these tasks run automatically after their respective publishing tasks
        tasks.register("replaceTestLocalFullSizeJars") {
            dependsOn(testLocalJarReplacementTasks)
        }
        tasks.register("replaceMavenLocalFullSizeJars") {
            dependsOn(mavenLocalJarReplacementTasks)
        }
    }
}

/**
 * Swaps the full-size JAR for [reducedJar] in the variants this project publishes. The POM, Gradle module metadata,
 * checksums, and signatures are then all generated for the reduced JAR.
 */
private fun Project.publishReducedJarOnly(
    kmpPublication: Boolean,
    reducedJar: Provider<RegularFile>,
    reduceJarSizeTask: TaskProvider<ProGuardTask>,
) {
    if (kmpPublication) {
        val publishedConfigurations = setOf("jvmApiElements-published", "jvmRuntimeElements-published")
        configurations.matching { it.name in publishedConfigurations }.all {
            val reducedArtifact = project.artifacts.add(name, reducedJar) {
                builtBy(reduceJarSizeTask)
                type = "jar"
            }
            // KGP copies the full-size JAR into these configurations lazily, after they're created
            outgoing.artifacts.all {
                if (this != reducedArtifact && type == "jar") outgoing.artifacts.remove(this)
            }
        }
        return
    }

    val javaComponent = components.findByName("java") as? AdhocComponentWithVariants
    if (javaComponent == null) {
        logger.debug("Skipping reduced JAR artifact for project: $name. No java component found.")
        return
    }
    mapOf("apiElements" to "compile", "runtimeElements" to "runtime").forEach { (elementsName, mavenScope) ->
        val elements = configurations.getByName(elementsName)
        // Publication-only, like KGP's *-published configurations, so builds keep consuming the full-size JAR
        val publishedElements = configurations.create("$elementsName-published") {
            isCanBeConsumed = false
            isCanBeResolved = false
            extendsFrom(elements)
            elements.attributes.keySet().forEach { key ->
                @Suppress("UNCHECKED_CAST")
                attributes.attribute(key as Attribute<Any>, elements.attributes.getAttribute(key)!!)
            }
        }
        artifacts.add(publishedElements.name, reducedJar) {
            builtBy(reduceJarSizeTask)
            type = "jar"
        }
        javaComponent.withVariantsFromConfiguration(elements) { skip() }
        javaComponent.addVariantsFromConfiguration(publishedElements) { mapToMavenScope(mavenScope) }
    }
}
