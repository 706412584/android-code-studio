plugins {
    id("com.android.application")
}

android {
    namespace = "io.twoyi"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.twoyi"
        minSdk = 27
        targetSdk = 28
        versionCode = 1
        versionName = "0.1"
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        jniLibs {
            // The guest loader is passed as a real filesystem path (TYLOADER),
            // so native libraries must be extracted instead of stored in the APK.
            useLegacyPackaging = true
        }
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
