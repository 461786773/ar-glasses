plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.kotlin.android) apply false
    // 纯 Kotlin JVM 模块（:cast-proto）与 Android 模块共用同一版本，只在根声明一次
    alias(libs.plugins.kotlin.jvm) apply false
}
