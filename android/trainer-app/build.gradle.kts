// APK UI riêng com.obdpi.trainer: vỏ mỏng quanh thư viện :trainer (cách teammate phát triển / thử UI một mình).
// Bản debug có test bench: chạy xe giả lập của gateway ngay trong app (cần mock.yaml + sim_vehicle.dbc trong assets).
// Trên Pi dùng APK tất cả trong một của :gateway thay cho APK này.
plugins {
    id("com.android.application")
}

android {
    namespace = "com.obdpi.trainer.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.obdpi.trainer"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Debug builds carry the gateway's own simulator profile for the built-in test source (src/debug của :trainer).
    sourceSets.getByName("debug").assets.srcDirs("../../config", "../../dbc")
    packaging {
        resources {
            excludes += setOf("META-INF/INDEX.LIST", "META-INF/DEPENDENCIES", "META-INF/versions/9/OSGI-INF/MANIFEST.MF")
        }
    }
}

dependencies {
    implementation(project(":trainer"))
}
