plugins {
    id("com.diffplug.spotless") version "8.9.0"
    id("com.android.application") version "8.13.2" apply false
    id("org.jetbrains.kotlin.android") version "2.3.21" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.3.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.3.21" apply false
    id("com.google.devtools.ksp") version "2.3.16" apply false
    id("androidx.room") version "2.7.2" apply false
    id("com.google.gms.google-services") version "4.6.0" apply false
}

spotless {
    kotlin {
        target("app/src/**/*.kt")
        targetExclude("app/src/generated/**/*.kt")
        ktlint("1.8.0")
        ktfmt("0.63").kotlinlangStyle()
    }
    kotlinGradle {
        target("*.gradle.kts", "app/*.gradle.kts")
        ktlint("1.8.0")
        ktfmt("0.63").kotlinlangStyle()
    }
}

tasks.register("qualityCheck") {
    group = "verification"
    description = "Checks Kotlin style, Android lint, and JVM unit tests."
    dependsOn("spotlessCheck", ":app:lintDebug", ":app:testDebugUnitTest")
}
