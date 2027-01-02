import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
}

// Server address and secret come from android/local.properties (never commit it):
//   agent.baseUrl=https://<pc>.<tailnet>.ts.net
//   agent.sharedSecret=<same value as AGENT_SHARED_SECRET on the server>
val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

fun localString(key: String): String {
    val value = localProps.getProperty(key, "").trim()
    return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
}

android {
    namespace = "com.user.agent"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.user.agent"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "1.0.0"

        // Real phones only; keeps the APK much smaller. Add "x86_64" for an emulator.
        ndk { abiFilters += "arm64-v8a" }

        buildConfigField("String", "AGENT_BASE_URL", localString("agent.baseUrl"))
        buildConfigField("String", "AGENT_SHARED_SECRET", localString("agent.sharedSecret"))
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        aidl = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            // Prevents duplicate native library clashes if both ONNX runtimes ship shared libs.
            pickFirsts += "lib/**/libonnxruntime.so"
        }
    }

    testOptions {
        // Lets Robolectric run Room tests on the computer (Step 05).
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    // Core (also provides @Keep, used by Step 03)
    implementation("androidx.core:core-ktx:1.15.0")

    // Privileged ADB-level access without root (Shizuku)
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    // Networking and JSON
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Room local databases (schedules, routines, mirrored skills)
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    // Steps 14-15 + Custom Voice Cloning:
    // Run `bash setup_models.sh` inside android/ to download sherpa-onnx-static-link-onnxruntime-2.0.4.aar
    // into app/libs/sherpa-onnx.aar and the wake-word / speaker ONNX models into assets/models/.
    implementation(files("libs/sherpa-onnx.aar"))
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")

    // Step 17 (optional Tier 3 on-device LLM): LiteRT-LM
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.1.0-alpha01")

    // Unit tests
    testImplementation("junit:junit:4.13.2")
    testImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("org.robolectric:robolectric:4.14.1")
    testImplementation("androidx.test:core-ktx:1.6.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
