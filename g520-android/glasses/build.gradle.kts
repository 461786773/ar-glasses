plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.goolton.g520.glasses"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.goolton.g520.glasses"
        minSdk = 28
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    signingConfigs {
        create("g520") {
            keyAlias = "platform"
            keyPassword = "g520key"
            storePassword = "g520key"
            storeFile = file("platform.jks")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("g520")
        }
        debug {
            // 眼镜上的 Wi-Fi / 蓝牙系统权限和 ContentCenter 需要平台签名。
            signingConfig = signingConfigs.getByName("g520")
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
    implementation(files("libs/content.aar"))
    implementation(libs.appcompat)
    implementation(libs.material)
    implementation(libs.constraintlayout)
    implementation(libs.gson)
}
