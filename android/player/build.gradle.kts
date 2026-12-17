// Plezy's Android player: the Nova (avos) engine, its views and the Android output helpers.
plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.edde746.plezy.player"
    compileSdk { version = release(37) { minorApiLevel = 2 } }

    defaultConfig {
        consumerProguardFiles("consumer-rules.pro")
        minSdk = 25
        // Device tests (src/androidTest), on a connected device.
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":shared"))
    // The decoder hold's answer and release (DecoderHoldGate).
    implementation(libs.kotlinx.coroutines.core)
    // Unit tests (src/test): the frame-rate vote's and the passthrough probe's rules, on JUnit 4 as AGP runs them.
    testImplementation(kotlin("test-junit"))
    androidTestImplementation(kotlin("test-junit"))
    androidTestImplementation(libs.androidx.test.runner)
}
