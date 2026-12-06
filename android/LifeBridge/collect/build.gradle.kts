plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.lifelogging.bridge"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    // 行为识别（静止 / 走路 / 跑步 / 骑车 / 乘车）。AOSP 没有等价 API；
    // 没有 GMS 的机器上 ActivityWatcher 会直接跳过，不影响其它采集。
    implementation("com.google.android.gms:play-services-location:21.3.0")
}
