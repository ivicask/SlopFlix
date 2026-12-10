package com.edde746.plezy.presentation.settings

import com.edde746.plezy.app.DevicePlatform

/**
 * A component this app ships or embeds, its licence (SPDX), where its source and licence text are ([url]), and the
 * folders of its licence texts in the app's bundled resources ([texts]: Android's assets, the desktop app's resources
 * folder, the Apple app's bundle), by default `licenses/<its name in lower case, spaces as dashes>`. The repository's
 * licenses/ folder holds them (licenses/README.md).
 */
internal class ThirdPartyNotice(
    val name: String,
    val license: String,
    val url: String,
    val texts: List<String> = listOf("licenses/" + name.lowercase().replace(' ', '-')),
)

internal object ThirdPartyNotices {
    /**
     * What the app on [platform] (one of [DevicePlatform]: the device the graph runs on) ships, the player ([playerStack]: on
     * Android Nova's engine and the libraries it links) and the shared core's libraries,
     * then per platform:
     * - Android and desktop: Compose Multiplatform with the AndroidX libraries it builds on, Coil, ZXing (QR codes),
     *   Sentry's Java SDK (crash reports), and OkHttp (Ktor's engine there) with the libraries the JVM builds pull in;
     * - Android: AndroidX Core, Activity and Browser, Guava's ListenableFuture (AndroidX Core's), Accompanist (Coil's),
     *   Sentry's Android SDK with its native SDK (libsentry.so), and Play Billing with the Play services libraries it
     *   brings;
     * - desktop: Skiko's native library ([skikoNatives]) with the AOSP code Skiko's NOTICE names, the SQLite JDBC driver
     *   with its SQLite, JmDNS (finding cast receivers), and the Java runtime a distribution bundles (JetBrains Runtime
     *   on Linux; the build's OpenJDK on Windows), and on Linux dbus-java (MPRIS) and what the Flatpak adds
     *   (build-flatpak.py): Noto Sans, the UI font, and the Ubuntu libraries libmpv links there (Lua, MuJS,
     *   libdisplay-info, bzip2);
     * - Apple: SKIE's runtime in the framework, SQLDelight's native driver SQLiter, Sentry's Cocoa SDK, Nuke (image
     *   loading) and Mozilla's root certificates (the player's trusted roots, curl's `cacert.pem`); on the Mac, Sparkle
     *   (updates);
     * - Android and Apple: Go Noto Current, the subtitle font libass falls back to (on Android with its Hangul
     *   companion, the same family).
     */
    fun forPlatform(platform: String): List<ThirdPartyNotice> = playerStack(platform) + common + when (platform) {
        DevicePlatform.IOS, DevicePlatform.IPADOS -> apple + subtitleFont
        DevicePlatform.MACOS -> apple + subtitleFont + listOf(
            ThirdPartyNotice("Sparkle", "MIT AND BSD-2-Clause AND Zlib", "https://github.com/sparkle-project/Sparkle"),
        )
        DevicePlatform.TVOS -> apple + subtitleFont
        DevicePlatform.ANDROID, DevicePlatform.ANDROID_TV -> compose + android
        DevicePlatform.WINDOWS -> skikoNatives(platform) + compose + desktop + listOf(
            ThirdPartyNotice("OpenJDK", JAVA_RUNTIME, "https://openjdk.org/legal/gplv2+ce.html"),
        )
        DevicePlatform.LINUX -> skikoNatives(platform) + compose + desktop + listOf(
            ThirdPartyNotice("JetBrains Runtime", JAVA_RUNTIME, "https://github.com/JetBrains/JetBrainsRuntime"),
            ThirdPartyNotice("dbus-java", "MIT", "https://github.com/hypfvieh/dbus-java"),
            // The Flatpak's own: its Noto Sans font and the Ubuntu libraries it adds (build-flatpak.py).
            ThirdPartyNotice("Noto Sans", "OFL-1.1", "https://github.com/notofonts/latin-greek-cyrillic"),
            ThirdPartyNotice("Lua", "MIT", "https://www.lua.org/license.html"),
            ThirdPartyNotice("MuJS", "ISC", "https://github.com/ccxvii/mujs"),
            ThirdPartyNotice("libdisplay-info", "MIT", "https://gitlab.freedesktop.org/emersion/libdisplay-info"),
            ThirdPartyNotice("bzip2", "bzip2-1.0.6", "https://sourceware.org/bzip2/"),
        )
        else -> throw IllegalArgumentException("no app is built for platform '$platform'")
    }

    /**
     * The player on [platform]: on Android, Nova Video Player's engine (avos) with its Java glue, and the libraries its
     * native code links. Each has its licence text in the app's licenses/.
     */
    private fun playerStack(platform: String): List<ThirdPartyNotice> =
        if (platform != DevicePlatform.ANDROID && platform != DevicePlatform.ANDROID_TV) {
            emptyList()
        } else {
            listOf(
                ThirdPartyNotice("Nova Video Player engine (avos)", "Apache-2.0", "https://github.com/nova-video-player/aos-avos", listOf("licenses/nova-avos")),
                ThirdPartyNotice("Nova MediaLib", "Apache-2.0", "https://github.com/nova-video-player/aos-MediaLib", listOf("licenses/nova-medialib")),
                ThirdPartyNotice("FFmpeg", "LGPL-2.1-or-later", "https://ffmpeg.org/legal.html", listOf("licenses/ffmpeg")),
                ThirdPartyNotice("dav1d", "BSD-2-Clause", "https://code.videolan.org/videolan/dav1d", listOf("licenses/dav1d")),
                ThirdPartyNotice("Opus", "BSD-3-Clause", "https://opus-codec.org/license/", listOf("licenses/opus")),
                ThirdPartyNotice("libmysofa", "BSD-3-Clause", "https://github.com/hoene/libmysofa", listOf("licenses/libmysofa")),
            )
        }

    /**
     * Skiko's native library on the desktop [platform]: Skiko, the Skia inside it and the libraries Skia builds in, at
     * the revisions Skia's DEPS pins at the tag Skiko builds, found in each platform's library by their strings
     * (licenses/README.md).
     */
    private fun skikoNatives(platform: String): List<ThirdPartyNotice> = skiko + when (platform) {
        DevicePlatform.WINDOWS -> skikoWindows
        DevicePlatform.LINUX -> skikoLinux
        else -> throw IllegalArgumentException("Skiko's native library ships on Windows and Linux, not '$platform'")
    }

    private const val JAVA_RUNTIME = "GPL-2.0-only WITH Classpath-exception-2.0"

    private val subtitleFont = ThirdPartyNotice("Go Noto Current", "OFL-1.1", "https://github.com/satbyy/go-noto-universal")

    private val freeType = ThirdPartyNotice("FreeType", "FTL OR GPL-2.0-or-later", "https://freetype.org/license.html")
    private val friBidi = ThirdPartyNotice("FriBidi", "LGPL-2.1-or-later", "https://github.com/fribidi/fribidi")
    private val harfBuzz = ThirdPartyNotice("HarfBuzz", "MIT-Modern-Variant", "https://github.com/harfbuzz/harfbuzz")

    private val common = listOf(
        // The standard library's own third-party parts (BSD-3-Clause, BSL-1.0) are listed there.
        ThirdPartyNotice("Kotlin", "Apache-2.0", "https://github.com/JetBrains/kotlin/tree/master/license"),
        ThirdPartyNotice("kotlinx.coroutines", "Apache-2.0", "https://github.com/Kotlin/kotlinx.coroutines"),
        ThirdPartyNotice("kotlinx.serialization", "Apache-2.0", "https://github.com/Kotlin/kotlinx.serialization"),
        ThirdPartyNotice("kotlinx-io", "Apache-2.0", "https://github.com/Kotlin/kotlinx-io"),
        ThirdPartyNotice("kotlinx-atomicfu", "Apache-2.0", "https://github.com/Kotlin/kotlinx-atomicfu"),
        ThirdPartyNotice("Ktor", "Apache-2.0", "https://github.com/ktorio/ktor"),
        ThirdPartyNotice("SQLDelight", "Apache-2.0", "https://github.com/sqldelight/sqldelight"),
        ThirdPartyNotice("cryptography-kotlin", "Apache-2.0", "https://github.com/whyoleg/cryptography-kotlin"),
        // Watch together.
        ThirdPartyNotice("Open Watch Party", "Apache-2.0", "https://github.com/edde746/openwatchparty"),
    )

    /** The texts of compose-multiplatform-core (Material 3, Navigation 3, Lifecycle: one repository). */
    private val composeCore = listOf("licenses/compose-multiplatform-core")

    /** Android and desktop: the Compose UI and the JVM libraries. */
    private val compose = listOf(
        ThirdPartyNotice("Compose Multiplatform", "Apache-2.0", "https://github.com/JetBrains/compose-multiplatform"),
        ThirdPartyNotice("Material 3 for Compose", "Apache-2.0", "https://github.com/JetBrains/compose-multiplatform-core", composeCore),
        ThirdPartyNotice("Navigation 3", "Apache-2.0", "https://github.com/JetBrains/compose-multiplatform-core", composeCore),
        ThirdPartyNotice("Lifecycle", "Apache-2.0", "https://github.com/JetBrains/compose-multiplatform-core", composeCore),
        ThirdPartyNotice("AndroidX", "Apache-2.0", "https://github.com/androidx/androidx"),
        ThirdPartyNotice("Coil", "Apache-2.0", "https://github.com/coil-kt/coil"),
        ThirdPartyNotice("ZXing", "Apache-2.0", "https://github.com/zxing/zxing"),
        ThirdPartyNotice("OkHttp", "Apache-2.0", "https://github.com/lysine-dev/okhttp"),
        ThirdPartyNotice("Okio", "Apache-2.0", "https://github.com/lysine-dev/okio"),
        // OkHttp embeds the list.
        ThirdPartyNotice("Public Suffix List", "MPL-2.0", "https://publicsuffix.org"),
        ThirdPartyNotice("SLF4J", "MIT", "https://github.com/qos-ch/slf4j"),
        ThirdPartyNotice("JSpecify", "Apache-2.0", "https://github.com/jspecify/jspecify"),
        ThirdPartyNotice("JetBrains Java Annotations", "Apache-2.0", "https://github.com/JetBrains/java-annotations"),
    )

    /** AndroidX's texts, which its Android-only libraries share with [compose]'s. */
    private val androidX = listOf("licenses/androidx")

    private val android = listOf(
        ThirdPartyNotice("AndroidX Core", "Apache-2.0", "https://github.com/androidx/androidx", androidX),
        ThirdPartyNotice("AndroidX Activity", "Apache-2.0", "https://github.com/androidx/androidx", androidX),
        ThirdPartyNotice("AndroidX Browser", "Apache-2.0", "https://github.com/androidx/androidx", androidX),
        // AndroidX Core's ListenableFuture.
        ThirdPartyNotice("Guava", "Apache-2.0", "https://github.com/google/guava"),
        ThirdPartyNotice("Accompanist", "Apache-2.0", "https://github.com/google/accompanist"),
        ThirdPartyNotice("Epitaph", "MIT", "https://github.com/abovevacant/epitaph"),
    )

    /** Both desktops' [skikoNatives]. */
    private val skiko = listOf(
        ThirdPartyNotice("Skiko", "Apache-2.0", "https://github.com/JetBrains/skiko"),
        ThirdPartyNotice("Skia", "BSD-3-Clause", "https://skia.org"),
        ThirdPartyNotice("ICU", "Unicode-3.0", "https://github.com/unicode-org/icu"),
        harfBuzz,
        ThirdPartyNotice("libpng", "libpng-2.0", "https://github.com/pnggroup/libpng"),
        ThirdPartyNotice("libjpeg-turbo", "IJG AND BSD-3-Clause AND Zlib", "https://github.com/libjpeg-turbo/libjpeg-turbo"),
        ThirdPartyNotice("libwebp", "BSD-3-Clause", "https://chromium.googlesource.com/webm/libwebp"),
        // Chromium's zlib, whose SIMD code is under Chromium's licence.
        ThirdPartyNotice("zlib", "Zlib AND BSD-3-Clause", "https://chromium.googlesource.com/chromium/src/third_party/zlib"),
        ThirdPartyNotice("Expat", "MIT", "https://github.com/libexpat/libexpat"),
        ThirdPartyNotice("Wuffs", "Apache-2.0", "https://github.com/google/wuffs"),
    )

    /** Skia's Direct3D backend. */
    private val skikoWindows = listOf(
        ThirdPartyNotice("SPIRV-Cross", "Apache-2.0", "https://github.com/KhronosGroup/SPIRV-Cross"),
        ThirdPartyNotice("D3D12 Memory Allocator", "MIT", "https://github.com/GPUOpen-LibrariesAndSDKs/D3D12MemoryAllocator"),
    )

    /** Skia's fonts through FreeType, and its RAW image decoding. */
    private val skikoLinux = listOf(
        freeType,
        ThirdPartyNotice("piex", "Apache-2.0", "https://github.com/google/piex"),
        ThirdPartyNotice("DNG SDK", "DNG SDK License Agreement", "https://android.googlesource.com/platform/external/dng_sdk"),
    )

    private val desktop = listOf(
        // Skiko's NOTICE: it contains code adapted from AOSP's frameworks/base.
        ThirdPartyNotice("Android Open Source Project", "Apache-2.0", "https://android.googlesource.com/platform/frameworks/base"),
        ThirdPartyNotice("SQLite JDBC", "Apache-2.0 AND BSD-2-Clause", "https://github.com/xerial/sqlite-jdbc"),
        ThirdPartyNotice("SQLite", "Public domain", "https://sqlite.org/copyright.html"),
        ThirdPartyNotice("kotlinx-datetime", "Apache-2.0", "https://github.com/Kotlin/kotlinx-datetime"),
        ThirdPartyNotice("JetBrains Runtime API", "Apache-2.0", "https://github.com/JetBrains/JetBrainsRuntimeApi"),
        ThirdPartyNotice("JmDNS", "Apache-2.0", "https://github.com/jmdns/jmdns"),
    )

    private val apple = listOf(
        ThirdPartyNotice("SKIE", "Apache-2.0", "https://github.com/touchlab/SKIE"),
        ThirdPartyNotice("SQLiter", "Apache-2.0", "https://github.com/touchlab/SQLiter"),
        ThirdPartyNotice("Stately", "Apache-2.0", "https://github.com/touchlab/Stately"),
        ThirdPartyNotice("Nuke", "MIT", "https://github.com/kean/Nuke"),
        // Its SentryCrash is KSCrash's, with code from fishhook and from Apple's objc4 and CoreFoundation (APSL-2.0),
        // whose source is at the link, and its CPU and compiler headers are WebKit's (BSD-2-Clause).
        ThirdPartyNotice("Sentry Cocoa SDK", "MIT AND BSD-3-Clause AND BSD-2-Clause AND APSL-2.0", "https://github.com/getsentry/sentry-cocoa"),
        // Mozilla's root certificates (NSS's certdata.txt) as curl extracts them: mpv's trusted roots.
        ThirdPartyNotice("Mozilla CA Certificates", "MPL-2.0", "https://curl.se/docs/caextract.html"),
    )

}
