import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val media3Version = "1.11.1"

// ABIs we have the NDI runtime for (downloaded by scripts/fetch-ndi-sdk.sh).
val ndiAbis = listOf("arm64-v8a", "armeabi-v7a").filter { file("src/main/jniLibs/$it/libndi.so").exists() }
if (ndiAbis.isEmpty()) {
    throw GradleException("NDI SDK missing: run firetv/scripts/fetch-ndi-sdk.sh first")
}

android {
    namespace = "org.mandir.tvreceiver"
    compileSdk = 36

    defaultConfig {
        applicationId = "org.mandir.tvreceiver"
        // Android 8.0+ (Fire OS 7 and newer): AAudio for NDI sound.
        minSdk = 26
        targetSdk = 34
        versionCode = 12
        versionName = "1.2.0"
        ndk {
            abiFilters += ndiAbis
        }
        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_STL=c++_shared"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    signingConfigs {
        // A fixed key kept in the repo so every build (local or CI) can be
        // installed over the previous one with `adb install -r`.
        // This app is only sideloaded on the mandir's own TVs; replace the key
        // if you ever publish it anywhere.
        create("shared") {
            storeFile = file("mandirtv.keystore")
            storePassword = "mandirtv"
            keyAlias = "mandirtv"
            keyPassword = "mandirtv"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("shared")
        }
        debug {
            signingConfig = signingConfigs.getByName("shared")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-exoplayer-rtsp:$media3Version")
    implementation("androidx.media3:media3-exoplayer-hls:$media3Version")
    implementation("androidx.media3:media3-ui:$media3Version")
}
