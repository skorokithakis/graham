plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "com.stavros.graham"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.stavros.graham"
        minSdk = 24
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"

        // Only arm64 is packaged because the sherpa-onnx native libraries (used for Silero
        // VAD) ship a copy per CPU type, and the other three added about 89 MB. The app is
        // only sideloaded onto a modern arm64 phone, so x86 emulators and 32-bit phones are
        // deliberately unsupported.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // The debug keystore is committed so that every machine, including the throwaway build
    // sandbox, signs with the same key and new APKs install over old ones. The repository is
    // public, so anyone can sign an APK that Android accepts as an update to Graham. This is
    // accepted because Graham is only sideloaded for personal use.
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    kotlinOptions {
        jvmTarget = "11"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material3)
    implementation(libs.okhttp)
    implementation(libs.javawebsocket)
    implementation(libs.slf4j.nop)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.datasource.okhttp)
    implementation(libs.markdown.renderer.m3)
    implementation(files("libs/sherpa-onnx-1.12.32.aar"))
    debugImplementation(libs.compose.ui.tooling)
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
