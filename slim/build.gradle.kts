plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// 设置页单 HTML 以仓库根目录的 webhook-settings.html 为准，构建前同步进 assets。
val syncSettingsHtml = tasks.register<Copy>("syncSettingsHtml") {
    from(rootProject.file("webhook-settings.html"))
    into(layout.projectDirectory.dir("src/main/assets"))
    rename { "settings.html" }
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(syncSettingsHtml) }

android {
    namespace = "cn.xianyum.evreport"
    compileSdk = 34

    defaultConfig {
        applicationId = "cn.xianyum.evreport"
        minSdk = 29
        // 与 BYDMate 一致：targetSdk 29 保留 DiLink 上的旧行为（后台启动服务、明文回环例外）
        targetSdk = 29
        versionCode = 1
        versionName = "1.0.0"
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

    packaging {
        resources {
            // BouncyCastle 及其传递依赖 jspecify 自带重复的 META-INF 条目，打包器会报冲突；
            // META-INF/versions 下的 JPMS/OSGi 元数据 Android 完全不使用，统一排除
            excludes += setOf(
                "META-INF/LICENSE.md",
                "META-INF/NOTICE.md",
                "META-INF/versions/**",
            )
        }
    }
}

androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            if (output is com.android.build.api.variant.impl.VariantOutputImpl) {
                output.outputFileName.set("XianYumEvReport.apk")
            }
        }
    }
}

dependencies {
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    // 重启后自动恢复 ADB：为无线调试的 TLS(STLS) 握手生成自签名证书
    implementation("org.bouncycastle:bcpkix-jdk18on:1.85")
}
