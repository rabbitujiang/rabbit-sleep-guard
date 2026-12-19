plugins {
    id("com.android.application")
}

// Standalone status UI and accessibility service. Keep the signing boundary with the main app.
android {
    namespace = "com.rabbit.sleepguard.hands"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.rabbit.sleepguard.hands"
        minSdk = 26
        targetSdk = 35
        versionCode = 2
        versionName = "1.1.0"
    }

    buildTypes {
        release {
            val keystorePath = providers.environmentVariable("ANDROID_KEYSTORE_PATH").orNull
            if (keystorePath != null) {
                signingConfig = signingConfigs.create("release") {
                    storeFile = file(keystorePath)
                    storePassword = providers.environmentVariable("ANDROID_KEYSTORE_PASSWORD").get()
                    keyAlias = providers.environmentVariable("ANDROID_KEY_ALIAS").get()
                    keyPassword = providers.environmentVariable("ANDROID_KEY_PASSWORD").get()
                }
            }
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        aidl = true
    }

    sourceSets {
        getByName("main") {
            java.srcDir("../shared/java")
            aidl.srcDir("../shared/aidl")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
