import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing comes from keystore.properties (git-ignored) when present; see
// keystore.properties.example. Without it, release builds are signed with the debug key so
// they still install over a debug build without losing data.
val keystoreProps = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

android {
    namespace = "com.dnsmith.thrummm"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.stillbell.notifications"
        minSdk = 31
        targetSdk = 33
        versionCode = 3
        versionName = "1.2"
    }

    signingConfigs {
        // Debug builds, including the ones GitHub Actions makes, share one checked-in test key, so
        // each new test build installs over the previous one and keeps its data. It's only a
        // debug key; release builds use keystore.properties.
        getByName("debug") {
            storeFile = rootProject.file("keys/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
        if (keystoreProps.isNotEmpty()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    // No Google-readable dependency metadata blob in the APK (F-Droid asks for this too).
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        resources {
            // Kotlin reflection metadata; the app doesn't use kotlin-reflect.
            excludes += listOf("kotlin/**", "META-INF/*.version", "META-INF/*.kotlin_module")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation(project(":tasks"))
}
