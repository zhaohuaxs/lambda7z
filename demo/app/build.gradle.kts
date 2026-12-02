// 消费方 app：唯一目的就是把 AAR 的真实链路跑通。
//
// 注意这里没有任何 :lambda7z 工程依赖，只有一条坐标。若 AAR 里少了 .so、
// 或者 consumer-rules 没带上，这个 app 会在装机/运行阶段暴露出来。

plugins {
    id("com.android.application")
}

android {
    namespace = "dev.lambda7z.demo"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.lambda7z.demo"
        minSdk = 24
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        ndk {
            // AAR 里只发了 arm64-v8a（x86_64 待补），这里跟着收窄。
            abiFilters += "arm64-v8a"
        }
    }

    buildTypes {
        release {
            // 故意开 R8：用来验证 AAR 自带的 consumer-rules 保住了 native 方法。
            // 用 debug 签名便于直接 adb install。
            isMinifyEnabled = true
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
            )
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    buildFeatures {
        buildConfig = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("io.github.zhaohuaxs:lambda7z-android:0.1.0")
}
