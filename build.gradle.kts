plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.gms.google-services") version "4.4.2"
    id("com.google.firebase.crashlytics") version "3.0.2"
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
    compileSdk = 34

    defaultConfig {
        applicationId = "com.cyclingloop.app"
        minSdk = 24
        targetSdk = 34
        versionCode = 103
        versionName = "8.6.22"
    }

    signingConfigs {
        getByName("debug") {
            val ks = listOf(file("madar-debug.keystore"), file("../madar-debug.keystore")).firstOrNull { it.exists() }
            if (ks != null) {
                storeFile = ks
                storePassword = "madar1234"
                keyAlias = "madarkey"
                keyPassword = "madar1234"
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
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-analytics")
    implementation("com.google.firebase:firebase-crashlytics")
    implementation("com.google.firebase:firebase-firestore")
    implementation("com.google.firebase:firebase-auth")
}

// v8.6.22: extract embedded voice clips (MADAR_VOICE_CLIPS base64 in
// assets/index.html) to assets/voice/*.mp3 for the native MediaPlayer queue.
// The repo is flat and text-only, so clips travel inside index.html and are
// materialized at build time.
tasks.register("extractVoiceClips") {
    doLast {
        val html = file("src/main/assets/index.html").readText()
        val names = listOf(
            "arrive", "dist_10", "dist_100", "dist_1000", "dist_20", "dist_200",
            "dist_30", "dist_300", "dist_40", "dist_50", "dist_500", "dist_60",
            "finish", "fuel", "left", "pause", "paused_motion", "preview_end",
            "reroute", "resume", "right", "slight_left", "slight_right",
            "start", "straight", "test", "uturn", "water"
        )
        val outDir = file("src/main/assets/voice")
        outDir.mkdirs()
        for (name in names) {
            val m = Regex("'" + name + "':\\s*'([A-Za-z0-9+/=]+)'").find(html)
                ?: throw GradleException("voice clip $name not found in index.html")
            val bytes = java.util.Base64.getDecoder().decode(m.groupValues[1])
            file(outDir, "$name.mp3").writeBytes(bytes)
        }
        println("extractVoiceClips: wrote ${names.size} clips to assets/voice")
    }
}
tasks.named("preBuild") { dependsOn("extractVoiceClips") }
