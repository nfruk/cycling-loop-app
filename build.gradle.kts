plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Auto-sync root-uploaded icons into res/mipmap-xxhdpi before resource linking
val mipmapDir = file("src/main/res/mipmap-xxhdpi")
mipmapDir.mkdirs()
listOf("ic_launcher.png", "ic_launcher_round.png").forEach { iconName ->
    val rootIcon = file("../$iconName")
    val targetIcon = file("src/main/res/mipmap-xxhdpi/$iconName")
    if (rootIcon.exists()) {
        rootIcon.copyTo(targetIcon, overwrite = true)
    }
}

android {
    namespace = "com.cyclingloop.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.cyclingloop.app"
        minSdk = 24
        targetSdk = 34
        versionCode = 40
        versionName = "5.3.1"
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
}
