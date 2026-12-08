# Licence texts of what the app ships

Every component the app ships has a notice in its About screen
(`shared/src/commonMain/kotlin/com/edde746/plezy/presentation/settings/ThirdPartyNotices.kt`), and its licence texts
go with the app: this folder holds them, and About shows them offline when a notice is opened.

## Layout

`<group>/<folder>/<files>`: one folder per component (or per upstream repository several notices share), holding the
project's licence files with its copyright lines, unchanged. A folder is named after its notice, lower case with
spaces as dashes, unless the notice names it.

`apps.json` lists the groups the Android app takes:

| Group | What |
|---|---|
| `common` | the shared core's libraries (Kotlin, kotlinx, Ktor, SQLDelight, Open Watch Party...) |
| `compose` | Compose Multiplatform, AndroidX and the JVM libraries |
| `android` | the Android app's own libraries, and the player: Nova Video Player's engine (avos) and MediaLib, and the native libraries it links (FFmpeg, dav1d, Opus, libmysofa) |

The build copies each group's folders into the APK's `assets/licenses/` and checks every text arrived
(`android/app/build.gradle.kts`).
