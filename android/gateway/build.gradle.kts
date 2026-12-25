// App Android "OBD Gateway" + UI luyện tập "Nhịp lái" trong MỘT APK (từ 0.5.0) — chạy trên Raspberry Pi 4 (AOSP 16 của KonstaKANG; LineageOS cũng được), kết nối Vgate iCar Pro 2S qua
// Bluetooth và phát dữ liệu xe cho UI của teammate qua ws://127.0.0.1:8765 (hợp đồng v1, docs/CONTRACT.md).
plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.obdpi.gateway"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.obdpi.gateway"
        minSdk = 26          // Android 8.0+
        targetSdk = 34       // chạy trên AOSP 16 / LineageOS 23 (Android 16, API 36) cho Pi 4 — app cài như APK thường
        versionCode = 5
        versionName = "0.5.0"   // 0.5: APK tất cả trong một (gateway + UI luyện tập "Nhịp lái")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // APK cài tay lên Pi (không lên Play Store) -> ký bằng khoá debug cho đơn giản. Đổi nếu cần phát hành.
            signingConfig = signingConfigs.getByName("debug")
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
            excludes += setOf("META-INF/INDEX.LIST", "META-INF/DEPENDENCIES", "META-INF/versions/9/OSGI-INF/MANIFEST.MF")
        }
    }
}

// Đóng gói các file .yaml trong config/ (hồ sơ adapter), .yaml trong vehicles/ (hồ sơ xe) và .dbc trong dbc/ của
// repo vào assets/obdpi/ -> app dùng ĐÚNG các file mà bản Python dùng. Sửa trong repo rồi build lại là app nhận bản
// mới (trừ file bạn đã sửa tay trên máy, xem ConfigStore.kt). Thêm xe mới KHÔNG cần build: nhập file trên app.
abstract class CopyObdpiAssets : DefaultTask() {
    @get:InputDirectory
    abstract val configDir: DirectoryProperty

    @get:InputDirectory
    abstract val dbcDir: DirectoryProperty

    @get:InputDirectory
    abstract val vehiclesDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        val targets = mapOf(configDir.get().asFile to "yaml", dbcDir.get().asFile to "dbc", vehiclesDir.get().asFile to "yaml")
        for ((src, ext) in targets) {
            val dst = File(out, "obdpi/${src.name}").apply { mkdirs() }
            src.listFiles { f -> f.isFile && f.extension == ext }?.forEach { it.copyTo(File(dst, it.name), overwrite = true) }
        }
    }
}

val copyObdpiAssets = tasks.register<CopyObdpiAssets>("copyObdpiAssets") {
    configDir.set(rootProject.layout.projectDirectory.dir("../config"))
    dbcDir.set(rootProject.layout.projectDirectory.dir("../dbc"))
    vehiclesDir.set(rootProject.layout.projectDirectory.dir("../vehicles"))
    outputDir.set(layout.buildDirectory.dir("generated/obdpiAssets"))
}

androidComponents {
    onVariants { variant ->
        variant.sources.assets?.addGeneratedSourceDirectory(copyObdpiAssets, CopyObdpiAssets::outputDir)
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":client"))
    implementation(project(":trainer")) // UI luyện tập (teammate) trong cùng APK: đọc xe qua ws://127.0.0.1:8765 như cũ
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    testImplementation(kotlin("test-junit"))
    testImplementation("junit:junit:4.13.2")
}
