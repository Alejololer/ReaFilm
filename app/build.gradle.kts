plugins {
    id("com.android.application")
}

android {
    namespace = "dev.reafilm"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.reafilm"
        minSdk = 29 // Android 10+: GLES 3.1 compute is near-universal there
        targetSdk = 36
        versionCode = 5
        versionName = "0.4.1"
    }
    defaultConfig { ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") } }
    packaging { jniLibs.useLegacyPackaging = true }   // compressed: the APK is shared by hand
    androidResources { noCompress += "task" }
    buildTypes {
        release {
            // ponytail: signed with this PC's debug key (~/.android/debug.keystore, back it up), so it installs over the
            // copies already out there without losing their RAWs. An own key only matters for a store.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
}

dependencies {
    // palm detection (Palm.kt). Left out: usage statistics to Google (sinTelemetria/) and engines only other tasks use
    implementation("com.google.mediapipe:tasks-vision:1.5.0") {
        exclude(group = "com.google.android.datatransport")
        exclude(module = "litertlm-android"); exclude(module = "litert"); exclude(module = "litert-gpu")
    }
    // only its native engine: its own dependencies bring boot receivers, background services and permissions
    implementation("com.google.ai.edge.litert:litert:2.4.2") { isTransitive = false }
}
