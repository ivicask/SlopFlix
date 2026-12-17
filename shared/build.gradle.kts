import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType
import plezy.buildlogic.GenerateChapterMarkerModel
import plezy.buildlogic.GenerateRegistrations

plugins {
    id("plezy.strings")
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.android.kmp.library) apply false
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.sqldelight)
}

// Hosts without an Android SDK build with -Pplezy.android=false (settings.gradle.kts). The Android plugin then
// isn't applied at all: applied without its target, it fails configuration ("compileSdk version is not set").
// Android Lint analyses a KMP library's Android target (androidMain, jvmAndAndroidMain, commonMain) only with its own
// plugin; :app-android's lint then checks it against the app's minSdk (checkDependencies).
val androidEnabled = extra["plezy.android"] as Boolean
if (androidEnabled) {
    apply(plugin = libs.plugins.android.kmp.library.get().pluginId)
    apply(plugin = libs.plugins.android.lint.get().pluginId)
}

kotlin {
    jvmToolchain(27)

    // jvmAndAndroidMain: plain JDK code both JVM targets run (the loopback OAuth redirect receiver of desktop and
    // Android sign-in, the OkHttp engine, language names and decimals); an actual the two would copy goes there. It
    // runs on Android's API 25 too, which has no java.time (API 26): lintDebug fails on such a call.
    applyDefaultHierarchyTemplate {
        common {
            group("jvmAndAndroid") {
                withJvm()
                // The Android KMP library plugin's target isn't a KotlinAndroidTarget, which withAndroidTarget() matches.
                withCompilations { it.target.platformType == KotlinPlatformType.androidJvm }
            }
        }
    }

    if (androidEnabled) {
        extensions.configure<KotlinMultiplatformAndroidLibraryTarget>("android") {
            namespace = "com.edde746.plezy.shared"
            compileSdk { version = release(37) { minorApiLevel = 2 } }
            // -Pplezy.deviceTests=true builds this module for its device tests alone, at minSdk 30: DEX takes the
            // spaces in commonTest's backticked test names from version 040 (Android 11) on, and d8 refuses them
            // below it. The app can't consume that build (its minSdk is 25), so nothing else builds with the flag.
            minSdk = if (providers.gradleProperty("plezy.deviceTests").map(String::toBoolean).getOrElse(false)) 30 else 25
            compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
            // Device tests run commonTest and src/androidDeviceTest on a real Android runtime (its JCA stack and regex
            // engine differ from the desktop JVM's), from the APK `:shared:assembleAndroidDeviceTest` builds with the
            // flag above. Their names are DEX names: letters, digits, spaces, `$-_` and most of Unicode, no other ASCII.
            withDeviceTestBuilder { sourceSetTreeName = "test" }.configure {
                instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
            }
        }
    }

    // The JVM target: the unit tests run on it.
    jvm {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    sourceSets {
        // `T` and the other string accessors, generated from shared/i18n/*.i18n.json (build-logic's plezy.strings).
        // As a task-backed source directory it makes every compilation of commonMain depend on the generator.
        commonMain { kotlin.srcDir(tasks.named("generateStrings")) }
        commonMain.dependencies {
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.atomicfu)
            implementation(libs.kotlinx.serialization.json)
            // JCA on Android and the JVM tests.
            implementation(libs.cryptography.core)
            implementation(libs.cryptography.provider.optimal)
            // HTTP (OkHttp).
            implementation(libs.ktor.client.core)
            // The anime mapping datasets (trackers/ids): cached files, parsed as streams.
            implementation(libs.kotlinx.io.core)
            implementation(libs.kotlinx.serialization.json.io)
            // Watch together: rooms, sync and matching on Open Watch Party (its relays' WebSockets go through the app's
            // HttpClient, which installs WebSockets).
            implementation(libs.openwatchparty)
            // Casting: its receiver's WebSocket server and its sender's WebSocket, on raw sockets, with Ktor's WebSocket
            // framing.
            implementation(libs.ktor.network)
            implementation(libs.ktor.websockets)
        }
        // One OkHttp engine for desktop and Android (net/PlatformHttpEngine.jvmAndAndroid.kt).
        getByName("jvmAndAndroidMain").dependencies {
            implementation(libs.ktor.client.okhttp)
        }
        // The desktop's DNS-SD for casting (cast/JmdnsCastDiscovery.kt).
        jvmMain.dependencies {
            implementation(libs.jmdns)
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
        }
        if (androidEnabled) {
            // Android pins the JCA provider (crypto/CryptoProvider.android.kt), which needs the JDK provider API.
            getByName("androidMain").dependencies {
                implementation(libs.cryptography.provider.jdk)
            }
            getByName("androidDeviceTest").dependencies {
                implementation(libs.androidx.test.runner)
            }
        }
    }
}

// -- this build's registrations --
// Client registrations with outside services become generated objects in commonMain, so every app (Android, desktop,
// the Apple framework) ships the same ones. Each value comes from a Gradle property or, for CI, an environment
// variable; a build without them leaves that service or flow out. The values ship in the binary, as for every native
// client of these services. Secrets that must stay private live on the server instead: MyAnimeList's and AniList's
// on the tracker relay, the Sign in with Apple key on the hosted instance.
/**
 * Registers a [GenerateRegistrations] task: each config field from Gradle property `<prefix>.<field>`, else the
 * environment variable [fields] names, else its entry in [defaults], else blank.
 */
fun registrations(
    task: String,
    objectName: String,
    visibility: String,
    configType: String,
    doc: String,
    prefix: String,
    fields: Map<String, String>,
    defaults: Map<String, String> = emptyMap(),
) = tasks.register<GenerateRegistrations>(task) {
    this.objectName.set(objectName)
    this.visibility.set(visibility)
    this.configType.set(configType)
    this.doc.set(doc)
    propertyPrefix.set(prefix)
    for ((field, env) in fields) {
        values.put(
            field,
            providers.gradleProperty("$prefix.$field").orElse(providers.environmentVariable(env)).orElse(defaults[field] ?: ""),
        )
    }
    output.set(layout.buildDirectory.dir("generated/plezy/$task/commonMain/kotlin"))
}

// The tracker services. The client IDs (and Trakt's secret, which its device flow sends) are public (every app sends
// them to the service). SlopFlix is a fork: Plezy's registrations and relay are not used, so every value is blank (the
// trackers are left out) unless a build passes its own.
val generateTrackerConfig = registrations(
    task = "generateTrackerConfig",
    objectName = "com.edde746.plezy.trackers.BuildTrackerConfig",
    visibility = "public",
    configType = "TrackerConfig",
    doc = "This build's tracker registrations; blank values leave their services out.",
    prefix = "plezy.trackers",
    fields = mapOf(
        "traktClientId" to "PLEZY_TRAKT_CLIENT_ID",
        "traktClientSecret" to "PLEZY_TRAKT_CLIENT_SECRET",
        "simklClientId" to "PLEZY_SIMKL_CLIENT_ID",
        "simklLegacyClientId" to "PLEZY_SIMKL_LEGACY_CLIENT_ID",
        "mdblistClientId" to "PLEZY_MDBLIST_CLIENT_ID",
        "malClientId" to "PLEZY_MAL_CLIENT_ID",
        "relayBaseUrl" to "PLEZY_TRACKER_RELAY_URL",
    ),
)

// Plezy's application on Discord, which Rich Presence's handshake names and Discord shows the activity as ("Watching
// Plezy"). The ID is public (every client sends it) and defaults to Plezy's; a fork can point at its own, and a
// blank one leaves Rich Presence out: no Discord switch, nothing connects (DiscordConfig).
val generateDiscordConfig = registrations(
    task = "generateDiscordConfig",
    objectName = "com.edde746.plezy.presentation.player.BuildDiscordConfig",
    visibility = "public",
    configType = "DiscordConfig",
    doc = "This build's Discord application; a blank one leaves Rich Presence out.",
    prefix = "plezy.discord",
    fields = mapOf("applicationId" to "PLEZY_DISCORD_APPLICATION_ID"),
)

// Crash reports' Sentry DSN: blank by default, so only a build given one sends reports. The release workflow passes
// its secret as PLEZY_SENTRY_DSN; development, CI and harness builds have none. The commit names Sentry's release
// (`plezy@<commit7>`): -Pplezy.crashReports.commit, else GitHub Actions' GITHUB_SHA, else the checkout's HEAD, else
// blank (`plezy@unknown`) where the sources aren't a git checkout.
val generateCrashReportConfig = registrations(
    task = "generateCrashReportConfig",
    objectName = "com.edde746.plezy.crash.BuildCrashReportConfig",
    visibility = "public",
    configType = "CrashReportConfig",
    doc = "This build's crash-report endpoint; blank sends none.",
    prefix = "plezy.crashReports",
    fields = mapOf("dsn" to "PLEZY_SENTRY_DSN"),
)
generateCrashReportConfig.configure {
    val head = providers.exec {
        commandLine("git", "rev-parse", "HEAD")
        workingDir = rootDir
        isIgnoreExitValue = true
    }.standardOutput.asText.map { it.trim() }
    values.put(
        "commit",
        providers.gradleProperty("plezy.crashReports.commit").orElse(providers.environmentVariable("GITHUB_SHA")).orElse(head),
    )
}
kotlin.sourceSets.commonMain {
    kotlin.srcDir(generateTrackerConfig)
    kotlin.srcDir(generateDiscordConfig)
    kotlin.srcDir(generateCrashReportConfig)
}

// Persistence (SQLDelight). databases/<N>.db is the schema version N as a release shipped it; `check` runs
// verifyCommonMainPlezyDatabaseMigration, which fails unless each, migrated by migrations/<N>.sqm onwards, equals the
// schema the .sq files declare. Version 1 shipped in the 3.0 betas (databases/1.db), so every schema change is the
// next migrations/<N>.sqm (the schema version is the last one's N + 1); a release step, snapshotReleasedDatabaseSchema,
// writes the version a release ships.
sqldelight {
    databases {
        create("PlezyDatabase") {
            packageName.set("com.edde746.plezy.data.db")
            // SQLDelight's oldest dialect, SQLite 3.18 (Android API 26). The app's minSdk 25 ships SQLite 3.9, so the
            // .sq files keep to what 3.9 has; the Apple and JDBC builds are newer.
            dialect(libs.sqldelight.sqlite.dialect)
            schemaOutputDirectory.set(layout.projectDirectory.dir("src/commonMain/sqldelight/databases"))
            verifyMigrations.set(true)
        }
    }
}

// The release step: snapshots the schema version the release ships as databases/<version>.db. A version already
// snapshotted shipped in an earlier release, so the task refuses it: the schema changed without a migration.
val databaseSnapshots = layout.projectDirectory.dir("src/commonMain/sqldelight/databases")
val databaseMigrations = fileTree("src/commonMain/sqldelight") { include("**/*.sqm") }
val checkDatabaseSnapshotIsNew = tasks.register("checkDatabaseSnapshotIsNew") {
    val snapshots = databaseSnapshots.asFile
    val migrations = databaseMigrations
    doLast {
        val version = (migrations.files.maxOfOrNull { it.nameWithoutExtension.toInt() } ?: 0) + 1
        val snapshot = snapshots.resolve("$version.db")
        check(!snapshot.exists()) {
            "Schema version $version shipped already (${snapshot.name}): add the migration to ${version + 1} first"
        }
    }
}
tasks.matching { it.name == "generateCommonMainPlezyDatabaseSchema" }.configureEach { mustRunAfter(checkDatabaseSnapshotIsNew) }
tasks.register("snapshotReleasedDatabaseSchema") {
    group = "release"
    description = "Writes the schema version this release ships as src/commonMain/sqldelight/databases/<version>.db."
    dependsOn(checkDatabaseSnapshotIsNew, "generateCommonMainPlezyDatabaseSchema")
}

// SQLDelight's verifier fails without a snapshot to migrate ("requires a database file"), so it is skipped where there
// is none. Its task doesn't count the snapshots among its inputs (a new or changed databases/<N>.db reused an earlier
// result from the build cache), so they're added here.
tasks.matching { it.name == "verifyCommonMainPlezyDatabaseMigration" }.configureEach {
    val snapshots = databaseSnapshots.asFile
    inputs.files(fileTree(snapshots) { include("*.db") }).withPropertyName("releaseSnapshots").withPathSensitivity(PathSensitivity.RELATIVE)
    onlyIf("a release snapshot (databases/<N>.db) exists") { snapshots.listFiles { file -> file.extension == "db" }?.isNotEmpty() == true }
}

// -- playback: the chapter marker model --
// src/commonMain/models/chapter_marker_model.bin (playback/ChapterMarkerClassifier) becomes one generated Kotlin source
// in commonMain as base64 string constants of at most 60 000 characters (under the JVM's 64 KiB constant limit), so
// every app ships the same bytes with no platform resource API.
val generateChapterMarkerModel = tasks.register<GenerateChapterMarkerModel>("generateChapterMarkerModel") {
    model.set(layout.projectDirectory.file("src/commonMain/models/chapter_marker_model.bin"))
    output.set(layout.buildDirectory.dir("generated/plezy/chapterMarkerModel/commonMain/kotlin"))
}
kotlin.sourceSets.commonMain { kotlin.srcDir(generateChapterMarkerModel) }

// The generated database code is data's implementation detail, so it is made internal: the Apple framework then
// exports the repositories only, not every query class and row type (the generated `Profile` row would otherwise
// take data.profile.Profile's Swift name). SQLDelight has no visibility option; this runs as part of its task, so
// cached outputs are already rewritten.
tasks.withType<app.cash.sqldelight.gradle.SqlDelightTask>().configureEach {
    doLast {
        val topLevelPublic = Regex("^public (?=(data class|class|interface|object|fun|val) )", RegexOption.MULTILINE)
        outputDirectory.get().asFile.walk().filter { it.extension == "kt" }.forEach { file ->
            val text = file.readText()
            val rewritten = text.replace(topLevelPublic, "internal ")
            if (rewritten != text) file.writeText(rewritten)
        }
    }
}

kotlin {
    // data/DatabaseFactory is an expect class: each platform opens its database its own way.
    compilerOptions { freeCompilerArgs.add("-Xexpect-actual-classes") }
    sourceSets {
        commonMain.dependencies {
            implementation(libs.sqldelight.coroutines.extensions)
        }
        jvmMain.dependencies {
            implementation(libs.sqldelight.sqlite.driver)
        }
        if (androidEnabled) {
            getByName("androidMain").dependencies {
                implementation(libs.sqldelight.android.driver)
                implementation(libs.androidx.sqlite.framework)
            }
        }
    }
}

// Backticked test names in every module keep to letters, digits and spaces: Kotlin/Native rejects `,` `(` `)` `#`,
// Windows paths reject `"`, and d8 rejects `'`, `+`, `=` and other punctuation in a method name.
val checkTestNames = tasks.register("checkTestNames") {
    val sources = rootProject.fileTree(rootProject.projectDir) {
        include("**/src/test/**/*.kt", "**/src/*Test/**/*.kt")
        exclude("**/build/**", "**/node_modules/**", ".gradle/**")
    }
    val root = rootProject.projectDir
    inputs.files(sources).withPropertyName("testSources").withPathSensitivity(PathSensitivity.RELATIVE)
    doLast {
        val name = Regex("""fun\s+`([^`]*)`""")
        val bad = sources.files.sorted().flatMap { file ->
            file.readLines().withIndex().flatMap { (index, line) ->
                name.findAll(line).map { it.groupValues[1] }
                    .filter { test -> test.any { !(it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == ' ') } }
                    .map { "${file.relativeTo(root)}:${index + 1}: `$it`" }
            }
        }
        check(bad.isEmpty()) { "Test names with characters other than letters, digits and spaces:\n${bad.joinToString("\n")}" }
    }
}
tasks.named("jvmTest") { dependsOn(checkTestNames) }
