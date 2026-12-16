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
        versionCode = 1
        versionName = "0.1"
    }
}
