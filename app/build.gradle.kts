plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Firebase config is never committed: CI writes app/google-services.json from the GOOGLE_SERVICES_JSON secret.
// Without it the app still builds; calling then shows "Firebase is not configured".
if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
} else {
    logger.warn("app: google-services.json not found -> building WITHOUT Firebase (internet calls disabled)")
}

android {
    namespace = "com.amirjon.smarthome"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.amirjon.smarthome"
        minSdk = 25
        targetSdk = 34
        versionCode = 19
        versionName = "19.0-WebRTC"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    packaging {
        resources.excludes += setOf("META-INF/AL2.0", "META-INF/LGPL2.1")
    }
}

dependencies {
    implementation(project(":callcore"))

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
}
