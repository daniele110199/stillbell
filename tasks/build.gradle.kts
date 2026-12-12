plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

// Stillbell Tasks: turns notifications into a to-do list with the user's own AI provider.
// Kept dependency-free like the app: framework APIs and org.json only.
android {
    namespace = "app.stillbell.tasks"
    compileSdk = 34

    defaultConfig {
        minSdk = 31
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}
