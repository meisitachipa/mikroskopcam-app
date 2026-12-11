plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.mikroskopcam.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.mikroskopcam.app"
        minSdk = 21          // Android 5.0 Lollipop
        targetSdk = 35       // Kompatibel penuh sampai Android 15 & Android 16 (API 36)
        versionCode = 19
        versionName = "1.3.9"
        vectorDrawables.useSupportLibrary = true

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        }
        externalNativeBuild {
            cmake {
                arguments("-DANDROID_STL=none")
                cFlags("-O3", "-Wall")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    signingConfigs {
        create("fixedRelease") {
            storeFile = file("mikroskopcam-release.p12")
            storeType = "PKCS12"
            storePassword = "mikroskop2026"
            keyAlias = "mikroskopcam"
            keyPassword = "mikroskop2026"
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            // Keystore tetap: update APK berikutnya selalu bisa ditimpa langsung tanpa uninstall!
            signingConfig = signingConfigs.getByName("fixedRelease")
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.github.mik3y:usb-serial-for-android:3.8.1")
}
