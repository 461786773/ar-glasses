plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

/**
 * 照片质检 + 事件分组（photo_qc_D 端侧移植）。
 *
 * 设计约束：
 * 1. 全部算法是纯 Kotlin（只用 JDK），不引用 Android API、不引用 OpenCV、不编译期依赖 ORT，
 *    因此可以在 JVM 上直接跑单元测试，也便于和 PC 版 Python 做逐维对比。
 * 2. ONNX Runtime 通过反射加载（与 android-src 的 ClipEmbedder 约定一致），
 *    宿主需要时自行加 `com.microsoft.onnxruntime:onnxruntime-android` 依赖。
 * 3. 图片解码由宿主实现 [com.goolton.g520.qc.QcImageSource]，本模块只处理已解码的像素。
 */
android {
    namespace = "com.goolton.g520.qc"
    compileSdk = 35

    defaultConfig {
        minSdk = 28
        consumerProguardFiles("consumer-rules.pro")
    }

    testOptions {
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
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
