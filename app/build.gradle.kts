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
        versionCode = 23
        versionName = "2.1.0"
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
        listOf("libmp4decrypt.so", "libmp4mux.so").forEach { name ->
            val binary = file("src/main/jniLibs/arm64-v8a/$name")
            if (!binary.exists() || !binary.canExecute()) {
                throw GradleException("Missing executable ARM64 Bento4 $name. Run the native build workflow step.")
            }
        }
    }
}
tasks.named("preBuild").configure { dependsOn("verifyArm64Payload") }
