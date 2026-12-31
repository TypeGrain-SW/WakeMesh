import java.util.Properties

pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "WakeMesh"

include(":domain", ":protocol", ":channel", ":delivery", ":simulator")

// The JVM modules must build on machines without an Android SDK (AGENTS.md section 5).
val localSdk = rootDir.resolve("local.properties").takeIf { it.isFile }?.let { file ->
    Properties().apply { file.inputStream().use(::load) }.getProperty("sdk.dir")
}
val sdkDir = localSdk ?: System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
val jvmOnly = providers.gradleProperty("wakemesh.jvmOnly").map(String::toBoolean).getOrElse(false)

if (!jvmOnly && sdkDir != null && File(sdkDir).isDirectory) {
    include(":runtime-android", ":app")
} else {
    logger.lifecycle("WakeMesh: Android modules are excluded (jvmOnly=$jvmOnly, SDK configured=${sdkDir != null})")
}
