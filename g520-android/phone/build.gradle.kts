plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.goolton.g520.phone"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.goolton.g520.phone"
        // c_ble.aar 要求 minSdk 28
        minSdk = 28
        targetSdk = 34
        versionCode = 2
        versionName = "1.0"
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

    buildFeatures {
        buildConfig = true
    }

    /**
     * 模型文件必须**不压缩**进 APK。
     *
     * 默认 assets 会被 deflate 压缩，运行时要么读不出（路径不可用），
     * 要么必须先整包解压到内存/临时文件；noCompress 后可以直接按字节读，
     * 这也是官方的推荐做法（否则 ORT 无法做 mmap）。
     */
    androidResources {
        noCompress += listOf("onnx")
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
    // 协议、图表、算法都在 :core
    implementation(project(":core"))
    // 投屏协议（纯 Kotlin JVM）：握手 / 帧头 / BLE 指令
    implementation(project(":cast-proto"))
    // 拍照去重 / 质量评分（android-src 库）
    implementation(project(":biai-glasses"))
    implementation(libs.appcompat)
    implementation(libs.material)
    implementation(libs.constraintlayout)
    implementation(libs.lifecycle.livedata)
    implementation(libs.lifecycle.viewmodel.ktx)
    implementation(libs.lifecycle.runtime.ktx)
    implementation(libs.recyclerview)
    implementation(libs.core.ktx)
    implementation(libs.coroutines.android)
    implementation(libs.gson)
    // 幻灯片解码需要读 EXIF 方向（横拍/竖拍不转正会歪）
    implementation(libs.exifinterface)
    // 端侧推理：加载 assets/models/*.onnx（质检 D 模型 + 事件嵌入）
    implementation(libs.onnxruntime.android)
}
