plugins {
    id("com.android.application")
}

android {
    namespace = "com.rabbit.sleepguard"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.rabbit.sleepguard"
        minSdk = 26
        targetSdk = 35
        versionCode = 33
        versionName = "0.9.3"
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
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    buildFeatures {
        buildConfig = true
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

dependencies {
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
}
