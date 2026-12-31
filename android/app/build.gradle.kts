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
        versionCode = 22
        versionName = "0.14.0"
        // Build stamp (epoch-shortsha, same shape as desktop):
        // same-version Companion patches must be tellable
        // apart in both ends' logs (version handshake).
        val sha = System.getenv("GITHUB_SHA")?.take(7) ?: "dev"
        buildConfigField("String", "BUILD_STAMP",
            "\"${System.currentTimeMillis() / 1000}-$sha\"")
        // arm64-only (patched 2026-12-24): every phone this
        // runs on is arm64; the OpenVPN3/ML Kit/CameraX native
        // libs for armeabi-v7a/x86/x86_64 were dead download
        // weight. Same signer/versionCode, so it installs
        // over the universal build as a normal update.
        ndk { abiFilters += "arm64-v8a" }
    }

    lint { checkReleaseBuilds = false }
    signingConfigs {
        create("release") {
            // One permanent key (CI secrets), never the per-runner
            // debug key — debug-signed builds each had a different
            // signer, so updates would not install over the top.
            storeFile = file(System.getenv("ANDROID_KEYSTORE_FILE") ?: "missing.keystore")
            storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
            keyAlias = System.getenv("ANDROID_KEY_ALIAS")
            keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
        }
    }
    buildTypes {
        release {
            // R8 shrink (v0.9.0): material-icons-extended alone
            // is megabytes for five icons. Keep rules in
            // proguard-rules.pro cover OpenVPN JNI, ML Kit,
            // CameraX and WorkManager entry points.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    // buildConfig: Updater.VERSION reads versionName from here,
    // so the version lives in exactly one place.
    buildFeatures { compose = true; buildConfig = true }
    packaging {
        // Compress native libraries in the APK. The OpenVPN3
        // engine ships native libs; stored uncompressed they
        // added megabytes to the download for no benefit here.
        jniLibs { useLegacyPackaging = true }
    }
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
    // Embedded OpenVPN3 engine for the Companion-only VPN rung.
    // The library's own VpnService is removed in the manifest;
    // Companion declares its own so the tunnel can be allow-listed
    // to this package only. See Settings -> About for attribution.
    implementation("io.github.tim06:openvpn:1.1.3")
    implementation("io.github.tim06:basevpnprotocols:1.1.1")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    // BZip2 block decoding for BSDIFF40 delta updates
    // (Delta.kt); Android's stdlib has no bzip2. R8 keeps
    // only the bzip2 stream classes.
    implementation("org.apache.commons:commons-compress:1.26.2")
    testImplementation("junit:junit:4.13.2")
    // Real org.json for JVM unit tests (android.jar's is stubbed);
    // delta/relay codec tests exercise JSONObject directly.
    testImplementation("org.json:json:20240303")
}
