plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.cyclingloop.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.cyclingloop.app"
        minSdk = 24
        targetSdk = 34
        versionCode = 36
        versionName = "5.0.2"
    }

    signingConfigs {
        getByName("debug") {
            val ks = file("madar-debug.keystore")
            if (ks.exists()) {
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
