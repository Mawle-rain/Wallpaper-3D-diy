plugins {
    id("com.android.application")
}

android {
    namespace = "com.example.wallpaper3d"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.example.wallpaper3d"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1.0"
        ndk {
            abiFilters.add("arm64-v8a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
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

dependencies {
    // PickVisualMedia + ComponentActivity. Version 1.10.1 targets compileSdk 35.
    implementation("androidx.activity:activity:1.10.1")
    // Official OpenCV Android binding - arm64-v8a only (keeps APK size down).
    implementation("org.opencv:opencv:4.10.0")
}
