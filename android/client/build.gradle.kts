// SDK cho UI của teammate (Android app hoặc JVM): kết nối gateway qua WebSocket theo hợp đồng v1.
// Là thư viện Kotlin/JVM thuần -> app Android chỉ cần `implementation(project(":client"))`.
plugins {
    id("org.jetbrains.kotlin.jvm")
}

// Xuất bytecode Java 17 nhưng build được bằng JDK 17 hoặc 21 (không dùng jvmToolchain(17): máy không có đúng JDK 17
// thì Gradle báo "Cannot find a Java installation"). -Xjdk-release chặn gọi API mới hơn Java 17.
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        freeCompilerArgs.add("-Xjdk-release=17")
    }
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    api("com.squareup.okhttp3:okhttp:4.12.0")   // VehicleClient nhận OkHttpClient tuỳ chọn -> là API công khai

    testImplementation(kotlin("test-junit"))
    testImplementation("junit:junit:4.13.2")
}
