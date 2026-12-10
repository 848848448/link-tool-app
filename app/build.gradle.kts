plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.linktool.app"
    compileSdk = 34
buildFeatures { buildConfig = true }

    defaultConfig {
        applicationId = "com.linktool.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"
    }

    signingConfigs {
        create("release") {
            // Only wired up when the keystore file is present (restored
            // by the release workflow from repo secrets). A release must
            // never silently sign with a different key.
            val ks = file("keystore.p12")
            if (ks.exists()) {
                storeFile = ks
                storePassword = System.getenv("KEYSTORE_PASSWORD") ?: ""
                keyAlias = "linktool"
                keyPassword = System.getenv("KEY_PASSWORD")
                    ?: System.getenv("KEYSTORE_PASSWORD") ?: ""
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (file("keystore.p12").exists()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("org.jetbrains.kotlin:kotlin-stdlib:2.0.20")
    implementation("androidx.core:core-ktx:1.13.1")
implementation("androidx.activity:activity-ktx:1.9.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // No yt-dlp library in v1.0.0: the upstream ytdlp-android repo was
    // deleted from GitHub and JitPack answers 401 for its coordinates,
    // and the forks found are full apps, not libraries. The media
    // engine is a stub (see MediaEngine.kt) until a usable yt-dlp
    // library is available; the hunt chain still finds direct media.
}
