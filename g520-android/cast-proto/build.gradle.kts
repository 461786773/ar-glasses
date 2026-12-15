plugins {
    id("org.jetbrains.kotlin.jvm")
}

/**
 * 投屏协议：握手、16 字节帧头、BLE 指令与回执。
 *
 * 这里**不能**依赖 Android / BLE SDK：
 * - Pad 端与眼镜端要共用同一份编解码实现，两边都能 JVM 单测；
 * - 眼镜端引用 `content.aar`、Pad 端引用 `gd-ble-sdk-1.0.0.aar`，
 *   两个 SDK 都有 `com.goolton.ble` 包，混在一个模块里会撞包。
 *
 * 协议格式见《G520-眼镜端投屏-方案与开发交接-20261214》§7、§8、§14。
 */
java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinCompile>().configureEach {
    // 与 :phone / :core 的 jvmTarget 保持一致，产物可直接被 Android 模块消费
    kotlinOptions.jvmTarget = "17"
}

dependencies {
    // 业务 JSON 用 Gson 组装/解析：api 传递，调用方无需再声明
    api(libs.gson)

    testImplementation(libs.junit)
}
