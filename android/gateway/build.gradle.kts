// App Android "OBD Gateway" — chạy trên Raspberry Pi 4 (LineageOS / Android), kết nối Vgate iCar Pro 2S qua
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
        targetSdk = 34       // chạy tốt trên LineageOS 23 (Android 16) cho Pi 4
        versionCode = 3
        versionName = "0.3.0"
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

// Đóng gói các file .yaml trong config/ và .dbc trong dbc/ của repo vào assets/obdpi/ -> app dùng ĐÚNG các file
// mà bản Python dùng. Sửa config trong repo rồi build lại là app nhận bản mới (trừ file bạn đã sửa tay trên máy,
// xem ConfigStore.kt).
abstract class CopyObdpiAssets : DefaultTask() {
    @get:InputDirectory
    abstract val configDir: DirectoryProperty

    @get:InputDirectory
    abstract val dbcDir: DirectoryProperty

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        val targets = mapOf(configDir.get().asFile to "yaml", dbcDir.get().asFile to "dbc")
        for ((src, ext) in targets) {
            val dst = File(out, "obdpi/${src.name}").apply { mkdirs() }
            src.listFiles { f -> f.isFile && f.extension == ext }?.forEach { it.copyTo(File(dst, it.name), overwrite = true) }
        }
    }
}

val copyObdpiAssets = tasks.register<CopyObdpiAssets>("copyObdpiAssets") {
    configDir.set(rootProject.layout.projectDirectory.dir("../config"))
    dbcDir.set(rootProject.layout.projectDirectory.dir("../dbc"))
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
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
