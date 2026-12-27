import groovy.json.JsonSlurper
import java.util.Properties
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
    id("androidx.room")
}

// Firebase remains optional for local builds without project configuration.
if (file("google-services.json").exists()) apply(plugin = "com.google.gms.google-services")

val signingSettings =
    Properties().apply {
        val source = rootProject.file("../../.local/android.properties")
        if (source.exists()) source.inputStream().use { load(it) }
    }

fun signingValue(environment: String, property: String): String? =
    providers.environmentVariable(environment).orNull?.takeIf { it.isNotBlank() }
        ?: signingSettings.getProperty(property)?.takeIf { it.isNotBlank() }

val releaseKey = signingValue("KEYSTORE_PATH", "keystore")
val releasePassword = signingValue("KEYSTORE_PASSWORD", "password")
val releaseAlias = signingValue("KEY_ALIAS", "alias")
val releaseKeyPassword = signingValue("KEY_PASSWORD", "keyPassword") ?: releasePassword

val appMetadata =
    JsonSlurper()
        .parseText(
            providers
                .fileContents(rootProject.layout.projectDirectory.file("../../package.json"))
                .asText
                .get()
        ) as Map<*, *>

if (gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) }) {
    require(
        listOf(releaseKey, releasePassword, releaseAlias, releaseKeyPassword).all {
            !it.isNullOrBlank()
        }
    ) {
        "Release signing requires KEYSTORE_PATH, KEYSTORE_PASSWORD, KEY_ALIAS and KEY_PASSWORD"
    }
}

android {
    namespace = "dev.pexisgle.anmm"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.pexisgle.anmm"
        minSdk = 26
        targetSdk = 36
        versionCode = providers.gradleProperty("anmmVersionCode").orElse("1").get().toInt()
        versionName = appMetadata["version"] as String
        buildConfigField("String", "SERVER_ORIGIN", "\"https://anmm.pexisgle.dev\"")
        manifestPlaceholders["appHost"] = "anmm.pexisgle.dev"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    signingConfigs {
        if (releaseKey != null) {
            create("release") {
                storeFile = file(releaseKey)
                storePassword = releasePassword
                keyAlias = releaseAlias
                keyPassword = releaseKeyPassword
            }
        }
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isDebuggable = false
            isMinifyEnabled = false
            if (releaseKey != null) signingConfig = signingConfigs.getByName("release")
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
    packaging {
        resources.excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
    }
    testOptions { unitTests.isReturnDefaultValues = true }
    sourceSets {
        getByName("main") {
            java.srcDir("src/generated/kotlin")
            assets.srcDir("src/generated/assets")
        }
        getByName("test").resources.srcDirs("src/generated/assets", "src/generated/resources")
    }
}

kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

room { schemaDirectory("$projectDir/schemas") }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.06.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")
    implementation("androidx.navigation:navigation-compose:2.9.8")
    implementation("androidx.paging:paging-runtime:3.5.3")
    implementation("androidx.paging:paging-compose:3.5.3")
    // Keep all Room artifacts at 2.7.2: room-paging 2.8.5 drops table changes that arrive before
    // a list's first load finishes, which leaves the list stale until the next write.
    implementation("androidx.room:room-paging:2.7.2")
    implementation("io.insert-koin:koin-android:4.2.2")
    implementation("io.insert-koin:koin-androidx-workmanager:4.2.2")
    implementation("io.github.optimumcode:json-schema-validator:0.5.5")
    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.browser:browser:1.10.0")
    implementation("io.noties.markwon:core:4.6.2")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("androidx.datastore:datastore:1.3.0")
    implementation("androidx.datastore:datastore-preferences:1.3.0")
    implementation("androidx.room:room-runtime:2.7.2")
    implementation("androidx.room:room-ktx:2.7.2")
    implementation("net.zetetic:sqlcipher-android:4.22.0@aar")
    implementation("androidx.sqlite:sqlite:2.4.0")
    ksp("androidx.room:room-compiler:2.7.2")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.11.0")
    implementation("com.google.android.gms:play-services-location:21.4.0")
    implementation("io.ktor:ktor-client-core:3.4.5")
    implementation("io.ktor:ktor-client-cio:3.4.5")
    implementation(platform("com.google.firebase:firebase-bom:34.19.0"))
    implementation("com.google.firebase:firebase-messaging")
    implementation("io.ktor:ktor-client-content-negotiation:3.4.5")
    implementation("io.ktor:ktor-serialization-kotlinx-json:3.4.5")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test:runner:1.7.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("io.ktor:ktor-client-mock:3.4.5")
    androidTestImplementation("androidx.work:work-testing:2.12.0")
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.06.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
