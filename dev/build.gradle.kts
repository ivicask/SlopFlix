import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType

// Test-only code no release build links: the development session (DevSession.kt: `--dev` on desktop and Apple, the
// launch extras of Android's debug and harness builds), the test report's UiState→JSON model (jvmAndAndroidMain:
// Android's debug and harness builds and the desktop harness launcher write the same report). Android links it from
// its debug and harness build types, desktop from its harness source set, Apple from its Debug configuration.
plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library) apply false
}

// Hosts without an Android SDK build with -Pplezy.android=false (settings.gradle.kts), as :shared does.
val androidEnabled = extra["plezy.android"] as Boolean
if (androidEnabled) apply(plugin = libs.plugins.android.kmp.library.get().pluginId)

kotlin {
    jvmToolchain(27)

    applyDefaultHierarchyTemplate {
        common {
            group("jvmAndAndroid") {
                withJvm()
                withCompilations { it.target.platformType == KotlinPlatformType.androidJvm }
            }
        }
    }

    if (androidEnabled) {
        extensions.configure<KotlinMultiplatformAndroidLibraryTarget>("android") {
            namespace = "com.edde746.plezy.dev"
            compileSdk { version = release(37) { minorApiLevel = 2 } }
            minSdk = 25
            compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
        }
    }
    jvm {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":shared"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.ktor.client.mock)
        }
        getByName("jvmAndAndroidMain").dependencies {
            api(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        // The dev session's sign-in against a Jellyfin the tests fake (DevServersTest), on the desktop's database driver.
        jvmTest.dependencies {
            implementation(libs.ktor.client.mock)
        }
    }
}

// The app's cast receiver listens on the cast port (48640), else on a free one, and the demo phone (DevServersTest)
// reaches it over loopback. A JVM's socket is dual stack, and on macOS it binds a port another process's IPv4 socket
// listens on, which then gets every IPv4 connection: a Plezy app running on the Mac took the demo phone's. An IPv4
// socket's bind fails there, so the receiver takes a free port, as it does on Linux and Windows.
tasks.named<Test>("jvmTest") { systemProperty("java.net.preferIPv4Stack", "true") }
