pluginManagement {
    repositories {
        // 国内网络下 dl.google.com 常连接超时，优先走阿里云镜像
        maven {
            url = uri("https://maven.aliyun.com/repository/google")
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        maven {
            url = uri("https://maven.aliyun.com/repository/public")
        }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven {
            url = uri("https://maven.aliyun.com/repository/google")
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        maven {
            url = uri("https://maven.aliyun.com/repository/public")
        }
        google()
        mavenCentral()
    }
}

rootProject.name = "G520"
include(":core")
include(":phone")
include(":glasses")
include(":mvp")
// 照片质检 + 事件分组（纯 Kotlin，不依赖 Android / OpenCV / ORT 编译期依赖）
include(":qc")
// 投屏协议（纯 Kotlin JVM）：握手 / 帧头 / BLE 指令，Pad 与眼镜共用
include(":cast-proto")

// 眼镜端算法库（android-src 通过宿主 include，而不是拷贝进工程）
include(":biai-glasses")
project(":biai-glasses").projectDir = file("../android-src")
