import java.time.Duration

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

version = projectDir.resolve("../VERSION").readText().trim()

android {
    namespace = "com.bandwidth.rtc"
    compileSdk = 34

    defaultConfig {
        minSdk = 24
        // Instrumented tests run real WebRTC natives on an emulator or device; see src/androidTest
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

// A backstop for a unit test that hangs: the test task fails after this long instead of holding
// the machine (the per-test Timeout rules fail a single hung test much sooner).
tasks.withType<Test>().configureEach {
    timeout.set(Duration.ofMinutes(20))
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    api("io.getstream:stream-webrtc-android:1.3.7")

    testImplementation("junit:junit:4.13.2")
    testImplementation("io.mockk:mockk:1.13.8")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.7.3")

    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test:rules:1.5.0")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    // A WebSocket gateway for the device proof that runs through the real SignalingClient; same
    // OkHttp version as the main dependency
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
}
