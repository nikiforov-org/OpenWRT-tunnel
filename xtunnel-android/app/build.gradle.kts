// The Android app XTunnel. xtunnel-android/build.sh copies this project into its work directory with
// src/main/jniLibs/<abi>/libxtunnel.so (xtunnel-android/core) and src/main/assets/defaults.json (the profiles built
// in) and runs Gradle there; the signing key comes from the properties xtunnel.keystore, xtunnel.password, xtunnel.alias.
plugins {
    id("com.android.application") version "9.5.3"
}

android {
    namespace = "org.nikiforov.xtunnel"
    compileSdk = 36
    buildToolsVersion = "36.1.0"

    defaultConfig {
        applicationId = "org.nikiforov.xtunnel"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
    }

    signingConfigs {
        create("release") {
            storeFile = file(providers.gradleProperty("xtunnel.keystore").get())
            storePassword = providers.gradleProperty("xtunnel.password").get()
            keyAlias = providers.gradleProperty("xtunnel.alias").get()
            keyPassword = providers.gradleProperty("xtunnel.password").get()
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
    }

    // one APK per ABI: arm64-v8a for phones, armeabi-v7a for 32-bit ones, x86_64 for the emulator
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }
}

dependencies {
    implementation("com.google.zxing:core:3.5.4")
}
