plugins {
    alias(libs.plugins.kotlin.jvm)
    application
}

dependencies {
    implementation(project(":delivery"))
    implementation(project(":domain"))
    implementation(project(":protocol"))
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

application {
    mainClass = "dev.wakemesh.simulator.MainKt"
}

// Trace paths on the command line are relative to the repository root.
tasks.named<JavaExec>("run") {
    workingDir = rootDir
}

// The reliability suite is split into independent classes, see docs/simulator.md.
tasks.test {
    maxParallelForks = 2
    maxHeapSize = "384m"
}
