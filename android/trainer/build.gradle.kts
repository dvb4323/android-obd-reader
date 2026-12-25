// Giao diện luyện tập "Nhịp lái" (teammate), dạng THƯ VIỆN Android để nhúng vào:
//  - :gateway     -> APK tất cả trong một cho Pi: gateway + UI trong cùng một ứng dụng (com.obdpi.gateway);
//  - :trainer-app -> APK UI riêng com.obdpi.trainer (cách phát triển cũ, bản debug có test bench).
// UI chỉ đọc xe qua hợp đồng v1 (client SDK, ws://127.0.0.1:8765), không gọi thẳng vào gateway.
plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.obdpi.trainer"
    compileSdk = 34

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
    implementation(project(":client"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    debugImplementation(project(":core")) // test bench (src/debug): xe giả lập của gateway chạy ngay trong app
    testImplementation("junit:junit:4.13.2")
}
