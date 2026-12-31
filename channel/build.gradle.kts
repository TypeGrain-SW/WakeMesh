plugins {
    alias(libs.plugins.kotlin.jvm)
    // Certificates for tests, also of the modules that use this one.
    `java-test-fixtures`
}

dependencies {
    api(project(":protocol"))
    // The Android build is a plain jar with its own copy of protobuf, so it also works on the JVM.
    implementation(libs.tink.android)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

// Rewrites the committed frame. Tests only open it.
tasks.register<JavaExec>("generateFixtures") {
    description = "Regenerates src/test/resources/fixtures/channel/frame-v1.properties"
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "dev.wakemesh.channel.GenerateFrameFixtureKt"
    args(layout.projectDirectory.file("src/test/resources/fixtures/channel/frame-v1.properties").asFile.path)
}
