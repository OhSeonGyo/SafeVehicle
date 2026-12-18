plugins {
    id("com.android.application")
}

android {
    namespace = "com.alpaco.safevehicle"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.alpaco.safevehicle"
        minSdk = 26
        targetSdk = 37
        versionCode = 1
        versionName = "1.0.0"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }

        release {
            isMinifyEnabled     = true
            isShrinkResources   = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

// Kotlin Android 플러그인을 사용하는 경우
kotlin {
    compilerOptions.jvmTarget.set(
        org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    )
}

dependencies {
    implementation(files("libs/kii-secure-auth-1.0.0.aar"))

    implementation("androidx.activity:activity-ktx:1.13.0")
    implementation("androidx.room:room-runtime:2.8.5")
    implementation("com.google.code.gson:gson:2.15.0")
    implementation("com.google.dagger:hilt-android:2.61")
    implementation("com.google.mlkit:face-detection:16.1.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
}
