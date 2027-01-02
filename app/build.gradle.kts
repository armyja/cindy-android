plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.armyja.cindylite"
    compileSdk = 36
    lint {
        abortOnError = true
        checkReleaseBuilds = true
        xmlReport = true
        error += setOf("NewApi", "MissingPermission", "UnsafeImplicitIntentLaunch",
            "JavascriptInterface", "SetJavaScriptEnabled", "WebViewClientOnReceivedSslError",
            "MutableImplicitPendingIntent", "Wakelock", "WakelockTimeout")
    }
    bundle.language.enableSplit = false
    // Match locales_config.xml. Keep the default resources and the library translations
    // used by the app's Chinese and English UI in the single, sideloadable APK.
    androidResources.localeFilters += setOf("zh", "zh-rCN", "en")
    sourceSets["main"].jniLibs.srcDir(layout.buildDirectory.dir("generated/agentnet/jniLibs"))

    defaultConfig {
        applicationId = "dev.armyja.cindylite"
        minSdk = 28
        targetSdk = 36
        versionCode = 32
        versionName = "0.4.25"
        ndk { abiFilters += "arm64-v8a" }
    }

    val releaseKey = System.getenv("LITE_KEYSTORE")
    if (releaseKey != null) {
        signingConfigs.create("localRelease") {
            storeFile = file(releaseKey)
            storePassword = System.getenv("LITE_STORE_PASSWORD")
            keyAlias = "lite"
            keyPassword = storePassword
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (releaseKey != null) signingConfig = signingConfigs.getByName("localRelease")
        }
        // A tester can exercise release optimizations without sharing the production key.
        create("preview") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
            applicationIdSuffix = ".preview"
            signingConfig = signingConfigs.getByName("debug")
        }
        create("benchmark") {
            initWith(getByName("release"))
            matchingFallbacks += listOf("release")
            applicationIdSuffix = ".benchmark"
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}
kotlin { jvmToolchain(17) }

dependencies {
    implementation(project(":core"))
    lintChecks(project(":lint-rules"))
    implementation(platform("androidx.compose:compose-bom:2025.05.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.exifinterface:exifinterface:1.4.2")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}

// Keep local release credentials out of Cargo build scripts and JVM test workers.
val signingEnvironmentKeys = setOf("LITE_KEYSTORE", "LITE_STORE_PASSWORD")
val agentNetNative by tasks.registering(Exec::class) {
    setEnvironment(environment - signingEnvironmentKeys)
    val scripts = rootProject.file("scripts")
    inputs.files(scripts.resolve("build-agentnet.sh"), scripts.resolve("agentnet-sources.sha256"),
        file("src/main/cpp/agentnet_jni.c"))
    outputs.file(layout.buildDirectory.file("generated/agentnet/jniLibs/arm64-v8a/liblite_agentnet.so"))
    commandLine("bash", scripts.resolve("build-agentnet.sh"))
}
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("JniLibFolders") }
    .configureEach { dependsOn(agentNetNative) }

val licenseAssets by tasks.registering(Sync::class) {
    from(rootProject.files("LICENSE", "NOTICE", "THIRD_PARTY_NOTICES.md"))
    into(layout.buildDirectory.dir("generated/licenses/assets"))
}
android.sourceSets["main"].assets.srcDir(layout.buildDirectory.dir("generated/licenses/assets"))
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }
    .configureEach { dependsOn(licenseAssets) }
tasks.named("preBuild") { dependsOn(licenseAssets) }

// Enable the encrypted tunnel integration test when a host JNI build is available.
tasks.withType<Test>().configureEach {
    setEnvironment(environment - signingEnvironmentKeys)
    inputs.files(fileTree("src/main/res") { include("values*/*.xml") })
    providers.environmentVariable("LITE_NATIVE_TEST_DIR").orNull?.let { dir ->
        systemProperty("java.library.path", dir)
        inputs.files(fileTree(dir) { include("liblite_agentnet.*") })
    }
}
