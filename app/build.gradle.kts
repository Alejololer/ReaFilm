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
        versionCode = 3
        versionName = "0.3"
    }
    buildTypes {
        release {
            // ponytail: signed with this PC's debug key (~/.android/debug.keystore, back it up), so it installs over the
            // copies already out there without losing their RAWs. An own key only matters for a store.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
}
