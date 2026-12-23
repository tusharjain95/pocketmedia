plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// No signing key lives in this repository. CI signs the release APK with signing/sign-release.sh,
// using the UPLOAD_KEYSTORE_* and LEGACY_KEYSTORE_* secrets (see README, "Signing").
// A release build here is therefore unsigned: it compiles and runs the tests, but does not install.

android {
    namespace = "app.pocketmedia"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.pocketmedia.server"
        minSdk = 21 // Android 5.0: keeps old spare phones usable as servers
        targetSdk = 34
        versionCode = (project.findProperty("versionCode") as String?)?.toIntOrNull() ?: 1
        versionName = (project.findProperty("versionName") as String?) ?: "0.1.0"
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            // Shrinking is off: the APK is small already and it avoids untested R8 surprises.
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Signed by CI only (signing/sign-release.sh). Deliberately no fallback: an APK signed
            // with a different key cannot install over an existing PocketMedia install.
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        abortOnError = false
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation("org.nanohttpd:nanohttpd:2.3.1")   // tiny embedded HTTP server
    implementation("com.google.zxing:core:3.5.3")     // QR code for the server URL

    testImplementation("junit:junit:4.13.2")
}
