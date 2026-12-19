plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.shawnrodis.homesteadcompanion"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.shawnrodis.homesteadcompanion"
        minSdk = 26
        targetSdk = 35
        // Companion has its own version line, separate from desktop.
        versionCode = 2
        versionName = "0.2.0"
    }

    lint { checkReleaseBuilds = false }
    buildTypes {
        release {
            isMinifyEnabled = false
            // Sideloaded like my other Android apps; signed with the
            // debug key so updates install over the top.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.00")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.2")
    implementation("androidx.work:work-runtime-ktx:2.9.0")
    implementation("com.google.mlkit:barcode-scanning:17.3.0")
    val camerax = "1.3.4"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
}
