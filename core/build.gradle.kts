import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.component.ProjectComponentIdentifier
import org.gradle.api.provider.MapProperty
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.TaskAction

plugins {
    id("org.jetbrains.kotlin.jvm")
}

kotlin { jvmToolchain(17) }

dependencies {
    testImplementation("junit:junit:4.13.2")
}

abstract class VerifyCoreDependenciesTask : DefaultTask() {
    @get:Input
    abstract val mainDeps: MapProperty<String, Set<String>>

    @get:Input
    abstract val testDeps: MapProperty<String, Set<String>>

    @TaskAction
    fun verify() {
        val allowedMain = setOf(
            "org.jetbrains.kotlin:kotlin-stdlib",
            "org.jetbrains:annotations"
        )
        val allowedTest = allowedMain + setOf(
            "junit:junit",
            "org.hamcrest:hamcrest-core"
        )
        val errors = mutableListOf<String>()
        for ((cfg, coords) in mainDeps.get()) {
            val forbidden = coords - allowedMain
            if (forbidden.isNotEmpty()) errors += "$cfg contains forbidden dependencies: $forbidden"
        }
        for ((cfg, coords) in testDeps.get()) {
            val forbidden = coords - allowedTest
            if (forbidden.isNotEmpty()) errors += "$cfg contains forbidden test dependencies: $forbidden"
        }
        if (errors.isNotEmpty()) throw GradleException(errors.joinToString("\n"))
    }
}

fun artifactCoords(configName: String) =
    configurations.named(configName).flatMap { it.incoming.artifacts.resolvedArtifacts }.map { artifacts ->
        artifacts.map { artifact ->
            when (val id = artifact.id.componentIdentifier) {
                is ProjectComponentIdentifier -> "project:${id.projectPath}"
                is ModuleComponentIdentifier -> "${id.group}:${id.module}"
                else -> "unknown:${artifact.id.displayName}"
            }
        }.toSortedSet()
    }

val verifyCoreDependencies by tasks.registering(VerifyCoreDependenciesTask::class) {
    group = "verification"
    description = "Reject project, Android, Compose, or extra runtime/test dependencies in :core."
    mainDeps.put("compileClasspath", artifactCoords("compileClasspath"))
    mainDeps.put("runtimeClasspath", artifactCoords("runtimeClasspath"))
    testDeps.put("testCompileClasspath", artifactCoords("testCompileClasspath"))
    testDeps.put("testRuntimeClasspath", artifactCoords("testRuntimeClasspath"))
}

tasks.named("test") { dependsOn(verifyCoreDependencies) }
tasks.named("check") { dependsOn(verifyCoreDependencies) }

tasks.withType<Test>().configureEach {
    setEnvironment(environment - setOf("LITE_KEYSTORE", "LITE_STORE_PASSWORD"))
}
