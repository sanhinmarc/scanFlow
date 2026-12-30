plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.scanflow.fr"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.scanflow.fr"
        minSdk = 26
        targetSdk = 35
        val runNum = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
        versionCode = 100 + runNum
        versionName = "1.0.$runNum"
    }

    signingConfigs {
        create("scanflow") {
            storeFile = file("scanflow-debug.jks")
            storePassword = "scanflow123"
            keyAlias = "scanflow"
            keyPassword = "scanflow123"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("scanflow")
        }
        release {
            signingConfig = signingConfigs.getByName("scanflow")
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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
        compose = true
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.11.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")

    // On-device OCR (ML Kit)
    implementation("com.google.mlkit:text-recognition:16.0.1")

    // Networking & HTML scraping
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jsoup:jsoup:1.18.3")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.9.0")
}
