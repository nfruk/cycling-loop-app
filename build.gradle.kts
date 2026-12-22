
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.gms.google-services") version "4.4.2"
    id("com.google.firebase.crashlytics") version "3.0.2"
}

import java.io.File
import java.security.MessageDigest
import java.util.Base64



// Signing password is NOT stored in code. It comes from the
// MADAR_KEYSTORE_PASSWORD environment variable (GitHub Actions secret).
// Fallback: XOR-decrypt an embedded ciphertext with a key derived from the
// keystore file itself (restored from the MADAR_KEYSTORE_B64 secret in CI),
// so CI keeps working until the dedicated secret is created.
fun madarKeystorePassword(ks: File): String {
    System.getenv("MADAR_KEYSTORE_PASSWORD")?.takeIf { it.isNotEmpty() }?.let { return it }
    val raw = Base64.getDecoder().decode("5el542ppDj970nJyI1j9hyXd2pttC6npuA==")
    val salt = raw.copyOfRange(0, 16)
    val data = raw.copyOfRange(16, raw.size)
    val ksB64 = Base64.getEncoder().encodeToString(ks.readBytes())
    val keyHex = MessageDigest.getInstance("SHA-256")
        .digest(ksB64.toByteArray(Charsets.UTF_8))
        .joinToString("") { b: Byte -> "%02x".format(b) }
    val saltHex = salt.joinToString("") { b: Byte -> "%02x".format(b) }
    val out = ByteArray(data.size)
    var pos: Int = 0
    var block: Int = 0
    while (pos < data.size) {
        val stream = MessageDigest.getInstance("SHA-256")
            .digest((keyHex + ":" + saltHex + ":" + block).toByteArray(Charsets.UTF_8))
        for (j: Int in 0 until stream.size) {
            if (pos + j >= data.size) break
            out[pos + j] = (data[pos + j].toInt() xor stream[j].toInt()).toByte()
        }
        pos += stream.size
        block++
    }
    return String(out, Charsets.UTF_8)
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
        versionCode = 123
        versionName = "8.6.42"
    }

    signingConfigs {
        getByName("debug") {
            val ks = listOf(file("madar-debug.keystore"), file("../madar-debug.keystore")).firstOrNull { it.exists() }
            if (ks != null) {
                storeFile = ks
                storePassword = madarKeystorePassword(ks)
                keyAlias = "madarkey"
                keyPassword = madarKeystorePassword(ks)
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



// v8.6.42 official release
