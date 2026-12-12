plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "dev.connpositor.client"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.connpositor.client"
        // Android 10: Galaxy Tab S6 Lite (2020) and newer.
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
    }
    testOptions {
        // android.util.Log etc. return defaults in JVM unit tests (Termux's emulator logs through it).
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }
    packaging {
        resources.excludes += "/META-INF/{AL2.0,LGPL2.1}"
        // Termux's pty library (local shells via TerminalSession): never loaded here, since terminals
        // are remote (TerminalEmulator is fed from the host). Left out, nothing can fail to load on
        // devices with 16 KB memory pages, which it is not aligned for.
        jniLibs.excludes += "**/libtermux.so"
    }
}

dependencies {
    implementation(project(":protocol"))
    implementation(libs.coroutines.android)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.termux.terminal.view)
    implementation(libs.termux.terminal.emulator)
    implementation(libs.androidsvg)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
}

tasks.withType<Test>().configureEach {
    // Integration tests talk to a running connpositor-host when CONNPOSITOR_IT=1.
    environment("CONNPOSITOR_IT", System.getenv("CONNPOSITOR_IT") ?: "")
    environment("CONNPOSITOR_IT_CONFIG", System.getenv("CONNPOSITOR_IT_CONFIG") ?: "")
    environment("CONNPOSITOR_IT_PORT", System.getenv("CONNPOSITOR_IT_PORT") ?: "")
    systemProperty("roborazzi.test.record", "true")
    systemProperty("robolectric.graphicsMode", "NATIVE")
    // DrawnSceneTest: more captured frames to compare (pairs of <name>.bin and <name>.png).
    System.getProperty("connpositor.drawnFrames")?.let { systemProperty("connpositor.drawnFrames", it) }
    maxHeapSize = "3g"
    testLogging { events("passed", "failed", "skipped"); showStandardStreams = true }
}
