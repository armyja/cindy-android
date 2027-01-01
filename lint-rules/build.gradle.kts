plugins {
    id("org.jetbrains.kotlin.jvm")
}

kotlin { jvmToolchain(17) }

// Keep the API and its test runtime aligned with the app's AGP 8.9.2.
val lintVersion = "31.9.2"
dependencies {
    compileOnly("com.android.tools.lint:lint-api:$lintVersion")
    testImplementation("com.android.tools.lint:lint-api:$lintVersion")
    testImplementation("com.android.tools.lint:lint-tests:$lintVersion")
    testImplementation("junit:junit:4.13.2")
}

tasks.jar {
    manifest.attributes["Lint-Registry-v2"] = "dev.armyja.lint.LiteIssueRegistry"
}

tasks.withType<Test>().configureEach {
    setEnvironment(environment - setOf("LITE_KEYSTORE", "LITE_STORE_PASSWORD"))
}
