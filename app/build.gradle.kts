plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val keystorePath: String? = System.getenv("KEYSTORE_FILE")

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
        // Only created in CI when a keystore is supplied (see README -> Signing).
        if (!keystorePath.isNullOrEmpty()) {
            create("release") {
                storeFile = file(requireNotNull(keystorePath))
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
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
