plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.protobuf)
}

dependencies {
    api(libs.protobuf.javalite)
    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.launcher)
}

protobuf {
    protoc {
        artifact = libs.protobuf.protoc.get().toString()
    }
    generateProtoTasks {
        all().configureEach {
            builtins.named("java") { option("lite") }
        }
    }
}

// Rewrites the committed golden files. Tests only compare with them.
tasks.register<JavaExec>("generateFixtures") {
    description = "Regenerates src/main/resources/fixtures/v1"
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass = "dev.wakemesh.protocol.fixtures.GenerateFixturesKt"
    args(layout.projectDirectory.dir("src/main/resources/fixtures/v1").asFile.path)
}
