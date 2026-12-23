plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The Drive API key lives in android/drive.key (one line, not committed). Without it the app asks for the key once.
val driveKey = rootProject.file("drive.key").let { if (it.exists()) it.readText().trim() else "" }

android {
    namespace = "app.findmine"
    compileSdk = 36
    defaultConfig {
        applicationId = "app.findmine"
        minSdk = 29
        targetSdk = 35
        versionCode = 21
        versionName = "0.10.0"
        ndk { abiFilters += listOf("arm64-v8a") }   // phones only; the x86_64 emulator build was 56 MB of the old APK
        buildConfigField("String", "DRIVE_KEY", "\"$driveKey\"")
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    androidResources { noCompress += "onnx" }
    packaging { jniLibs { useLegacyPackaging = true } }   // OpenCV library stored zipped: smaller APK
    buildTypes {
        release {
            isMinifyEnabled = true; isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")   // shortcut: debug key, so it installs; use a real key for the Play Store
        }
    }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    implementation("org.opencv:opencv:4.13.0")   // same YuNet + SFace code path as the Windows app
    testImplementation("junit:junit:4.13.2")
}
