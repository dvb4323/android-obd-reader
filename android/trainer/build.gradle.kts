plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.obdpi.trainer"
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
    kotlinOptions { jvmTarget = "17" }

    // The language is chosen in the app, so an app bundle must always install all of them.
    bundle { language { enableSplit = false } }

    // Debug builds carry the gateway's own simulator profile for the built-in test source (src/debug).
    sourceSets.getByName("debug").assets.srcDirs("../../config", "../../dbc")
    packaging {
        resources {
            excludes += setOf("META-INF/INDEX.LIST", "META-INF/DEPENDENCIES", "META-INF/versions/9/OSGI-INF/MANIFEST.MF")
        }
    }
}

dependencies {
    implementation(project(":client"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    debugImplementation(project(":core"))
    testImplementation("junit:junit:4.13.2")
}
