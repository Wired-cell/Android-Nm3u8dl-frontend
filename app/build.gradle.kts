plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.nm3u8.frontend"
    compileSdk = 35

    defaultConfig {
        applicationId = "app.nm3u8.frontend"
        minSdk = 29
        targetSdk = 35
        versionCode = 22
        versionName = "2.0.0"
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

tasks.register("verifyArm64Payload") {
    doLast {
        val binary = file("src/main/jniLibs/arm64-v8a/libmp4decrypt.so")
        if (!binary.exists() || !binary.canExecute()) {
            throw GradleException("Missing executable ARM64 Bento4 mp4decrypt. Run the native build workflow step.")
        }
    }
}
tasks.named("preBuild").configure { dependsOn("verifyArm64Payload") }
