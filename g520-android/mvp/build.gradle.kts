plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.goolton.g520.mvp"
    compileSdk = 35

    testOptions {
        // ExifInterface 在 JVM 单测里会调 android.util.Log 等桩方法
        unitTests.isReturnDefaultValues = true
    }

    defaultConfig {
        applicationId = "com.goolton.g520.mvp"
        // gd-ble-sdk 要求 minSdk 28
        minSdk = 28
        targetSdk = 34
        versionCode = 1
        versionName = "0.1-mvp"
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
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    // 协议与算法统一在 :core，:mvp 只保留联调台 UI
    implementation(project(":core"))
    implementation(libs.appcompat)
    implementation(libs.coroutines.android)
    implementation(libs.gson)

    // JVM 单测：org.json 在 JVM 上没有平台实现，需显式提供
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
