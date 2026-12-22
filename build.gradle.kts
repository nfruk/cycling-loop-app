
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.gms.google-services") version "4.4.2"
    id("com.google.firebase.crashlytics") version "3.0.2"
}

// Signing password is NOT stored in code. It comes from the
// MADAR_KEYSTORE_PASSWORD environment variable (GitHub Actions secret).
// Fallback: decrypt an embedded ciphertext with a key derived from the
// keystore file itself (restored from the MADAR_KEYSTORE_B64 secret in CI),
// so CI keeps working until the dedicated secret is created.
fun madarKeystorePassword(ks: java.io.File): String {
    System.getenv("MADAR_KEYSTORE_PASSWORD")?.takeIf { it.isNotEmpty() }?.let { return it }
    val cipherB64 = "U2FsdGVkX1/lS+5GJpqZFs2AbaYiMYTbwQ9outAyRPs="
    val raw = java.util.Base64.getDecoder().decode(cipherB64)
    val salt = raw.copyOfRange(8, 16)
    val data = raw.copyOfRange(16, raw.size)
    val ksB64 = java.util.Base64.getEncoder().encodeToString(ks.readBytes())
    val keyHex = java.security.MessageDigest.getInstance("SHA-256")
        .digest(ksB64.toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }
    val spec = javax.crypto.spec.PBEKeySpec(keyHex.toCharArray(), salt, 10000, 256 + 128)
    val derived = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
        .generateSecret(spec).encoded
    val cipher = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding")
    cipher.init(
        javax.crypto.Cipher.DECRYPT_MODE,
        javax.crypto.spec.SecretKeySpec(derived.copyOfRange(0, 32), "AES"),
        javax.crypto.spec.IvParameterSpec(derived.copyOfRange(32, 48))
    )
    return String(cipher.doFinal(data), Charsets.UTF_8)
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
    buildToolsVersion = "34.0.0"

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
