plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "cn.xianyum.evreport"
    compileSdk = 34

    defaultConfig {
        applicationId = "cn.xianyum.evreport"
        minSdk = 29
        // 与 BYDMate 一致：targetSdk 29 保留 DiLink 上的旧行为（后台启动服务、明文回环例外）
        targetSdk = 29
        versionCode = 2
        versionName = "1.1.0"
    }

    buildTypes {
        release {
            isMinifyEnabled = true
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

androidComponents {
    onVariants { variant ->
        // 输出文件名带上 versionName，例如 XianYumEvReport-v1.0.0.apk
        val apkName = "XianYumEvReport-v${android.defaultConfig.versionName ?: "unknown"}.apk"
        variant.outputs.forEach { output ->
            if (output is com.android.build.api.variant.impl.VariantOutputImpl) {
                output.outputFileName.set(apkName)
            }
        }
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // 纯 Java 二维码编码器（约 40KB，无传递依赖），用于手机扫码录入 Webhook 配置
    implementation("io.nayuki:qrcodegen:1.8.0")
}
