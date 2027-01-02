plugins {
    id("org.jetbrains.kotlin.jvm")
    `java-library`
}

// Pure Kotlin/JVM, standard library only: this module is the exact engine the Android
// app embeds, and it is also compiled and tested standalone on any desktop JVM
// (see scripts/run-core-tests.sh). No Android APIs may be introduced here.
kotlin {
    jvmToolchain(17)
}

dependencies {
    // Intentionally empty: zero external dependencies by design.
}
