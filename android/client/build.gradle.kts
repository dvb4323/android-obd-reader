// SDK cho UI của teammate (Android app hoặc JVM): kết nối gateway qua WebSocket theo hợp đồng v1.
// Là thư viện Kotlin/JVM thuần -> app Android chỉ cần `implementation(project(":client"))`.
plugins {
    id("org.jetbrains.kotlin.jvm")
}

kotlin {
    jvmToolchain(17)
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    api("com.squareup.okhttp3:okhttp:4.12.0")   // VehicleClient nhận OkHttpClient tuỳ chọn -> là API công khai

    testImplementation(kotlin("test-junit"))
    testImplementation("junit:junit:4.13.2")
}
