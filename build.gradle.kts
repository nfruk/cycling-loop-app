plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.gms.google-services") version "4.4.2"
    id("com.google.firebase.crashlytics") version "3.0.2"
}

import java.io.File



// Signing password is NOT stored in code and there is NO embedded
// fallback (removed in 8.6.49-beta: the old fallback was encrypted with a
// key derived from the keystore file itself, so anyone holding the file
// plus this public code could recover the password offline).
// The password comes only from the MADAR_KEYSTORE_PASSWORD environment
// variable: the GitHub Actions secret of that name in CI (passed through
// the workflow env), or a local environment variable for manual builds.
fun madarKeystorePassword(): String {
    return System.getenv("MADAR_KEYSTORE_PASSWORD")?.takeIf { it.isNotEmpty() }
        ?: throw GradleException(
            "MADAR_KEYSTORE_PASSWORD environment variable is not set; " +
            "refusing to sign without it (no embedded fallback)."
        )
}

// Auto-sync root-uploaded icons and google-services.json before resource linking
val mipmapDir = file("src/main/res/mipmap-xxhdpi")
mipmapDir.mkdirs()
listOf("ic_launcher.png", "ic_launcher_round.png").forEach { iconName ->
    val rootIcon = file("../$iconName")
    val targetIcon = file("src/main/res/mipmap-xxhdpi/$iconName")
    if (rootIcon.exists()) {
        rootIcon.copyTo(targetIcon, overwrite = true)
    }
}
val rootGs = file("../google-services.json")
if (rootGs.exists()) {
    rootGs.copyTo(file("google-services.json"), overwrite = true)
}

android {
    namespace = "com.cyclingloop.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.cyclingloop.app"
        minSdk = 24
        targetSdk = 34
        versionCode = 137
        versionName = "8.6.56"
    }

    signingConfigs {
        getByName("debug") {
            val ks = listOf(file("madar-debug.keystore"), file("../madar-debug.keystore")).firstOrNull { it.exists() }
            if (ks != null) {
                storeFile = ks
                storePassword = madarKeystorePassword()
                keyAlias = "madarkey"
                keyPassword = madarKeystorePassword()
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlin {
        compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation(platform("com.google.firebase:firebase-bom:35.3.0"))
    implementation("com.google.firebase:firebase-analytics")
    implementation("com.google.firebase:firebase-crashlytics")
    implementation("com.google.firebase:firebase-firestore")
    implementation("com.google.firebase:firebase-auth")
    implementation("com.google.firebase:firebase-ai")
    implementation("com.google.firebase:firebase-appcheck-playintegrity")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}


