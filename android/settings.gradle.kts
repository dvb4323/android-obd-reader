// Project Android của obdpi — mở thư mục `android/` bằng Android Studio (đã thử với Koala 2024.1.1, AGP 8.5.1).
pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "obdpi-android"

include(":core")     // lõi Kotlin thuần (JVM): ELM327, DBC, state, interlock, WebSocket server — chạy test trên PC
include(":client")   // thư viện cho UI của teammate: kết nối WebSocket hợp đồng v1
include(":gateway")  // app Android chạy trên Raspberry Pi 4 (AOSP 16 / LineageOS): foreground service + Bluetooth Vgate
include(":trainer")      // thư viện UI luyện tập "Nhịp lái" (teammate): nhúng vào :gateway và :trainer-app
include(":trainer-app")  // APK UI riêng com.obdpi.trainer (phát triển / thử UI một mình, có test bench ở bản debug)
