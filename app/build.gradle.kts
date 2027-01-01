plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "dev.wakemesh.app"
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }
    defaultConfig {
        applicationId = "dev.wakemesh.app"
        minSdk = 33
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    androidResources {
        localeFilters += listOf("en", "ru", "iw")
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            // Only for tests with the closed relay, see docs/adr/009-cloud-delivery.md. Never for a build that is given away.
            val relay = providers.gradleProperty("wakemesh.relay").orNull.orEmpty()
            val key = providers.gradleProperty("wakemesh.relayKeyFile").orNull?.let { path ->
                file(path).readLines().first { it.startsWith("ENROLL_KEY=") }.substringAfter('=').trim()
            }.orEmpty()
            buildConfigField("String", "RELAY", "\"$relay\"")
            buildConfigField("String", "RELAY_KEY", "\"$key\"")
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
    // The Binder clients are tested on the JVM: stubs of Binder must not throw there.
    testOptions { unitTests.isReturnDefaultValues = true }
    lint {
        abortOnError = true
        checkDependencies = true
        // Version freshness depends on the day of the run, so it must not break a reproducible build.
        disable += setOf("GradleDependency", "NewerVersionAvailable", "AndroidGradlePluginVersion", "OldTargetApi")
    }
}

androidComponents {
    // The WM/1 fixtures and schemas come as Java resources of :protocol. They are test data.
    onVariants(selector().withBuildType("release")) { variant ->
        variant.packaging.resources.excludes.addAll("fixtures/**", "**/*.proto")
    }
}

dependencies {
    implementation(project(":domain"))
    implementation(project(":runtime-android"))
    implementation(platform(libs.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    // Pairing by QR code. ZXing works without Google services.
    implementation(libs.camerax.core)
    implementation(libs.camerax.camera2)
    implementation(libs.camerax.lifecycle)
    implementation(libs.camerax.compose)
    implementation(libs.zxing.core)
    debugImplementation(libs.compose.ui.tooling)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.kotlinx.coroutines.test)
    testRuntimeOnly(libs.junit.launcher)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
    // Compose brings an older Espresso that fails on Android 16.
    androidTestImplementation(libs.androidx.test.espresso)
    debugImplementation(libs.compose.ui.test.manifest)
}
