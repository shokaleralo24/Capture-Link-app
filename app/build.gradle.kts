plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.capturelink.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.capturelink.app"
        minSdk = 24
        targetSdk = 35
        versionCode = 10
        versionName = "1.8.1"
    }

    signingConfigs {
        create("ras") {
            val ks = System.getenv("RAS_KEYSTORE_PATH")
            if (!ks.isNullOrBlank() && file(ks).exists()) {
                storeFile = file(ks)
                storePassword = System.getenv("RAS_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("RAS_KEY_ALIAS")
                keyPassword = System.getenv("RAS_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            val ras = signingConfigs.getByName("ras")
            signingConfig = if (ras.storeFile != null) ras else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    val media3 = "1.9.0"
    implementation("androidx.media3:media3-exoplayer:$media3")
    implementation("androidx.media3:media3-exoplayer-hls:$media3")
    implementation("androidx.media3:media3-exoplayer-dash:$media3")
    implementation("androidx.media3:media3-ui:$media3")
    implementation("androidx.media3:media3-effect:$media3")
    implementation("androidx.media3:media3-datasource-okhttp:$media3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.webkit:webkit:1.18.0")
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    implementation("com.github.bumptech.glide:glide:4.16.0")
    // FFmpeg audio decoder (AC-3, E-AC3, DTS, TrueHD ...) prebuilt for this Media3 version
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1")
}
