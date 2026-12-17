plugins {
    id("com.android.application")
}

android {
    namespace = "com.alpaco.safevehicle"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.alpaco.safevehicle"
        minSdk = 24
        targetSdk = 37
        versionCode = 1
        versionName = "1.0.0"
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
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

}

dependencies {
    implementation("androidx.activity:activity-ktx:1.13.0")
    implementation("com.google.mlkit:face-detection:16.1.7")
}
