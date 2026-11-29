plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.pedalstudio.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.pedalstudio.app"
        minSdk = 23
        targetSdk = 35
        versionCode = 2
        versionName = "1.1-usb-midi"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}
