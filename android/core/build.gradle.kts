// Lõi obdpi bằng Kotlin THUẦN (không phụ thuộc Android SDK):
//  - chạy trong app Android (module :gateway) trên Raspberry Pi 4,
//  - chạy được trên PC (JVM) để unit test và để dev không cần thiết bị.
plugins {
    id("org.jetbrains.kotlin.jvm")
}

kotlin {
    jvmToolchain(17)
}

// Dữ liệu tra cứu VIN/DTC dùng CHUNG với bản Python (src/obdpi/data) -> một nguồn duy nhất.
sourceSets {
    main {
        resources.srcDir(rootProject.file("../src/obdpi/data"))
    }
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")   // chỉ dùng JsonElement API, không cần plugin
    implementation("org.snakeyaml:snakeyaml-engine:2.10")            // đọc CÙNG file config/*.yaml với bản Python
    implementation("org.java-websocket:Java-WebSocket:1.6.0")        // WebSocket server (chạy được trên Android)

    testImplementation(kotlin("test-junit"))
    testImplementation("junit:junit:4.13.2")
    testImplementation(project(":client"))                           // test đầu-cuối: core server <-> client SDK
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}

tasks.test {
    // Test đọc trực tiếp config/ và dbc/ của repo (cùng file với bản Python) -> phát hiện ngay khi hai bản lệch nhau.
    systemProperty("obdpi.repoRoot", rootProject.file("..").absolutePath)
    testLogging {
        events("failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
