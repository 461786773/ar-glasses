plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.goolton.g520.core"
    compileSdk = 35

    defaultConfig {
        minSdk = 28
    }

    testOptions {
        // EegRecorder 里用了 android.util.Log；JVM 单测需要返回默认值而不是抛 "Stub!"
        unitTests.isReturnDefaultValues = true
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
    // BLE SDK 只在 :core 引一次，:phone / :mvp 通过 api 传递
    api(files("../phone/libs/gd-ble-sdk-1.0.0.aar"))
    // 质检 + 事件分组（纯 Kotlin）；Highlighter 直接消费 PhotoQc / EventGroup
    api(project(":qc"))
    implementation(libs.coroutines.android)
    implementation(libs.gson)
    implementation(libs.exifinterface)

    testImplementation(libs.junit)
    testImplementation(libs.json)
}
