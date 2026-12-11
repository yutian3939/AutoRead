import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.autoread"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.autoread"
        minSdk = 29
        targetSdk = 34
        versionCode = 10
        versionName = "1.4.4"
    }

    signingConfigs {
        // 仓库内置的开发签名：所有贡献者构建出的 APK 使用同一签名，可互相覆盖安装。
        // 仅用于开发/体验；公开仓库中的密钥不具保密性，请勿用于正式发布或商店分发。
        create("sharedDebug") {
            val keystore = rootProject.file("app/autoread-debug.keystore")
            if (!keystore.exists()) {
                throw GradleException(
                    "缺少共享调试签名：${keystore.absolutePath}\n" +
                        "该文件随仓库提供，请确认已完整检出（git checkout -- app/autoread-debug.keystore）。"
                )
            }
            storeFile = keystore
            storePassword = "autoread"
            keyAlias = "autoread"
            keyPassword = "autoread"
        }
    }

    buildTypes {
        debug {
            isDebuggable = true
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("sharedDebug")
        }
        release {
            // am instrument 要求目标包 debuggable，本工具只在个人设备使用
            isDebuggable = true
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources.excludes += setOf(
            "META-INF/AL2.0",
            "META-INF/LGPL2.1",
            "META-INF/LICENSE*",
            "META-INF/NOTICE*",
            "META-INF/DEPENDENCIES"
        )
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// shellom / shellom 的 POM 里锁定了较新的 AndroidX 版本，但本机只有 compileSdk 36 +
// AGP 8.13，因此把 AndroidX 相关依赖强制降到与 SDK 36 兼容的版本。
configurations.all {
    resolutionStrategy {
        force(
            "androidx.core:core:1.13.1",
            "androidx.core:core-ktx:1.13.1",
            "androidx.annotation:annotation:1.8.2",
            "androidx.test:runner:1.6.2",
            "androidx.test:core:1.6.1",
            "androidx.test:monitor:1.7.2"
        )
    }
}

dependencies {
    implementation("com.indidevs.android.virtumic:virtumic-core:0.1.0-alpha.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("dev.rikka.shizuku:aidl:13.1.5")

    // shellom 的 am instrument + UiAutomation 提权链路所需的测试运行时
    implementation("androidx.test:runner:1.7.0")
    implementation("androidx.test:core:1.7.0")
    implementation("androidx.test:monitor:1.8.0")
    implementation("junit:junit:4.13.2")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
}
