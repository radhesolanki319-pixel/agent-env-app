plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.agentenv.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.agentenv.app"
        minSdk = 26
        targetSdk = 28 // sideload-only: proven Termux/AntiGem formula, direct exec of prefix binaries (W^X off)
        versionCode = 21
        versionName = "0.21.0"

        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }

        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
            }
        }
    }

    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "agentenvdebug"
            keyPassword = "android"
            enableV1Signing = true
            enableV2Signing = true
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
        }
        release {
            // Sideload-only personal builds default to the same stable keystore
            // so release and debug updates install over the top unless overridden.
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    androidResources {
        // Keep the bundled Termux bootstrap archive uncompressed in APK assets
        // for fast streaming extraction on first launch.
        noCompress += listOf("zip")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }
}

dependencies {
    // Deliberately minimal dependencies: pure Android SDK + Kotlin stdlib
    // keeps APK lean and allows standalone kotlinc verification offline.
    implementation("org.jetbrains.kotlin:kotlin-stdlib:1.9.25")
}
