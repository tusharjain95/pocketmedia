plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val envKeystore: String? = System.getenv("KEYSTORE_FILE")
// Stable key committed to the repo so every CI build is signed identically and installs as an update.
// It is NOT secret. To use a private key instead, set the KEYSTORE_* secrets (see README).
val sideloadKeystore = rootProject.file("signing/pocketmedia-sideload.jks")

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

    signingConfigs {
        if (!envKeystore.isNullOrEmpty()) {
            create("release") {
                storeFile = file(requireNotNull(envKeystore))
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        } else if (sideloadKeystore.exists()) {
            create("release") {
                storeFile = sideloadKeystore
                storePassword = "pocketmedia"
                keyAlias = "pocketmedia"
                keyPassword = "pocketmedia"
            }
        }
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
            // Falls back to the debug key so an unsigned fork still produces an installable APK.
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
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
