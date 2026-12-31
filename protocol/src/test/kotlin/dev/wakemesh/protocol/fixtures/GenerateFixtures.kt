package dev.wakemesh.protocol.fixtures

import java.io.File

/** Rewrites the committed fixtures: `./gradlew :protocol:generateFixtures`. */
fun main(args: Array<String>) {
    val directory = File(args.single())
    directory.mkdirs()
    GoldenFixtures.all.forEach { File(directory, it.file).writeBytes(it.bytes) }
    File(directory, "manifest.json").writeText(GoldenFixtures.manifest())
    println("Wrote ${GoldenFixtures.all.size} fixtures to $directory")
}
