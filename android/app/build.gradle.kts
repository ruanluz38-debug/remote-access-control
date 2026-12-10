import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Assinatura de release: lida de variáveis de ambiente (GitHub Actions) ou de keystore.properties local.
val ksFile = System.getenv("RAC_KEYSTORE_FILE")
    ?: rootProject.file("keystore.properties").takeIf { it.exists() }?.let { f ->
        Properties().apply { f.inputStream().use { load(it) } }.getProperty("storeFile")
    }
val ksPass = System.getenv("RAC_KEYSTORE_PASSWORD")
    ?: rootProject.file("keystore.properties").takeIf { it.exists() }?.let { f ->
        Properties().apply { f.inputStream().use { load(it) } }.getProperty("storePassword")
    }

android {
    namespace = "com.rac.remoteaccess"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.rac.remoteaccess"
        minSdk = 26
        targetSdk = 35
        versionCode = (System.getenv("RAC_VERSION_CODE") ?: "1").toInt()
        versionName = "1.0.${System.getenv("RAC_VERSION_CODE") ?: "0"}"
    }

    signingConfigs {
        create("release") {
            if (ksFile != null && ksPass != null) {
                storeFile = file(ksFile)
                storePassword = ksPass
                keyAlias = "rac"
                keyPassword = ksPass
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (ksFile != null && ksPass != null) signingConfigs.getByName("release")
                            else signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // WebRTC (libwebrtc oficial empacotada no Maven Central)
    implementation("io.getstream:stream-webrtc-android:1.3.8")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
