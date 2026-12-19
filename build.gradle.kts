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


// v8.6.22: materialize embedded voice clips into a generated assets dir
val voiceAssetsDir = layout.buildDirectory.dir("generated/voiceAssets")
val extractVoiceClips = tasks.register("extractVoiceClips") {
    outputs.dir(voiceAssetsDir)
    doLast {
        val html = file("src/main/assets/index.html").readText()
        val names = listOf(
            "arrive", "dist_10", "dist_100", "dist_1000", "dist_20", "dist_200",
            "dist_30", "dist_300", "dist_40", "dist_50", "dist_500", "dist_60",
            "finish", "fuel", "left", "pause", "paused_motion", "preview_end",
            "reroute", "resume", "right", "slight_left", "slight_right",
            "start", "straight", "test", "uturn", "water"
        )
        val outDir = java.io.File(voiceAssetsDir.get().asFile, "voice")
        outDir.mkdirs()
        for (name in names) {
            val m = Regex("'" + name + "':\\s*'([A-Za-z0-9+/=]+)'").find(html)
            if (m != null) {
                val bytes = java.util.Base64.getDecoder().decode(m.groupValues[1])
                java.io.File(outDir, "$name.mp3").writeBytes(bytes)
            }
        }
    }
}
android {
    sourceSets {
        getByName("main") {
            assets.srcDir(files(voiceAssetsDir).builtBy(extractVoiceClips))
        }
    }
}
