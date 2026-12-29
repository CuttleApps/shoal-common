# Cuttle Apps common

Shared Android components for CuttleTube (`cuttletube`), CuttleFeed (`cuttlefeed`),
CuttleNotes (`cuttlenotes`) and the Cuttle Apps installer (`cuttleapps`). The packages
and artifact names keep their original names, so existing installs carry on updating. Licensed
under GPL-3.0-or-later (see LICENSE). The first component is `SupportCard`:
it preserves the host theme and accepts app-localised strings, accessibility
labels, a heart ImageVector and the donation callback. It has no app dependencies
and uses stable Compose Material3 APIs from BOM 2026.09.00.

## Using it in an app

In `dependencyResolutionManagement.repositories` in `settings.gradle.kts`:

```kotlin
maven("https://cuttleapps.github.io/shoal-common/") {
    content { includeGroup("io.github.shoalapps.common") }
}
```

Pin a published version in the root `shoal-common.version` file, then in the
Android app module:

```kotlin
implementation("io.github.shoalapps.common:shoal-ui:" + rootProject.file("shoal-common.version").readText().trim())
```

Import `io.github.shoalapps.common.ui.SupportCard`. Supply `title`, `description`,
`donateLabel`, `onDonateLabel`, `heartIcon`, optional `heartContentDescription`
(default null for a decorative icon), and `onDonate`. Localise visible strings in
the app before calling; keep the English phrases at the call site for catalogue
extraction. Squill supplies plain English and its filled heart; the other apps
use `AppLanguage.text(...)` and their rounded heart. The existing row click label
remains English, preserving its prior accessibility behaviour.

## Error reports and self-updates

`io.github.shoalapps.common.reports.ErrorReports` is the opt-in Sentry reporting the apps share:
consent is kept under the same `telemetry` preferences, nothing identifying is sent, and the
consent dialog takes the app's own English text and translate function. Construct it with an
`ErrorReports.Config` (DSN, app tag, version, debug flag and the dialog's text).

`io.github.shoalapps.common.update.GitHubUpdater(repo, asset)` finds, downloads and installs an
app's newest `build-<n>` release, following GitHub to the new address if the repository moves. Its `InstallResultReceiver` is declared in this library's
manifest, so apps drop their own.

A release can also hold smaller APKs for one processor type, named after the main one:
`CuttleTube-arm64-v8a.apk` beside `CuttleTube.apk`. The updater downloads the phone's own when it's
there. Always keep the main APK, with every processor type and under every name it has had: installed
copies ask for it by name.

Both are built against Sentry 8.62.0 and OkHttp 4.12.1 with `compileOnly`, so the app supplies
them. Apps that don't use these classes (Squill) don't carry either.

## Expressive shapes and settings tiles

`io.github.shoalapps.common:shoal-expressive` (same version as `shoal-ui`, which it includes) has
the Material 3 Expressive pieces: `PolygonShape`, `MorphShape`, `rememberMorphShape`,
`rememberSpin`, `rememberBreath`, `CookieAvatar` and `ShapeIcon`, and the settings tiles
`settingsGroup { row { shapes -> … } }`, `SettingsSection`, `SettingsToggle`, `SettingsLink`,
`SettingsChoices`, `SettingsTile` and `settingsTileColors()`, all in
`io.github.shoalapps.common.expressive`. It exposes Material 3 1.5.0-rc01, so an app compiles
and runs against the same version as the tiles. Squill stays on stable Material 3 and uses only
`shoal-ui`.

## Video controls and casting

`io.github.shoalapps.common:shoal-player` (same version, includes `shoal-expressive`) has what every
app shows on top of a video, in `io.github.shoalapps.common.player`:

- `VideoControls` with its gestures, `SeekBar`, `PlayPauseButton`, `FullscreenVideo` (pinch to fill),
  `sheetDrag` and `swipeDownToExit`. They need a `VideoHandle`, not an engine: `rememberVideoHandle(player)`
  makes one from a Media3 player, and an app with another engine writes its own.
- `cast.CastButton` and `cast.castable(...)`, which send the video to a TV with Google Cast or AirPlay and
  give the controls a handle for it. `cast.OnTvCover` covers the picture on the phone meanwhile.

Google Cast is spoken directly, without Google's closed library, so it works on phones without Google
Play Services and suits the GPL. AirPlay has no official way in from Android: this follows what the
[pyatv](https://pyatv.dev) project (MIT) worked out. The TV fetches from the phone (`Relay`) whatever it
can't fetch itself. Copy-protected video isn't supported. `ci/pretend_tvs.py` plays both kinds of TV in the
tests; it uses pyatv's and pychromecast's own code, and set `PRETEND_TVS` to a Python that has them to run it.

An app that targets Android 17 (SDK 37) must declare `ACCESS_LOCAL_NETWORK`; the button asks for it.

## How changes reach everyone

Pull requests build and test the library. Each main push publishes
`io.github.shoalapps.common:shoal-ui:1.0.<GITHUB_RUN_NUMBER>` plus sources.
Local builds use `1.0.0-SNAPSHOT`. Manual publication is restricted to main;
rerunning a release fails if it would change an existing version's bytes.

The publish workflow seeds `build/repo` from the `maven` branch before Gradle
publishes, so Maven metadata includes accumulated versions. It checks that all
existing version directories are unchanged, overlays the result, and writes
`latest.txt` only once the artifact is in place. Configure GitHub Pages to serve
the root of `maven`; no separate Pages deployment workflow is needed.

Artifacts: https://cuttleapps.github.io/shoal-common/io/github/shoalapps/common/shoal-ui/

Latest marker: https://cuttleapps.github.io/shoal-common/latest.txt

Each app checks hourly, tests and compiles a changed pin, commits it only on
success, then explicitly dispatches its release workflow. The initial `1.0.1`
app pins are placeholders to replace with the first published version.
Installed apps receive changes through an app rebuild and an update via Shoal.

## Working locally

Keep this repository beside an app checkout. Add this temporary composite build
to the app's `settings.gradle.kts` (outside `dependencyResolutionManagement`):

```kotlin
includeBuild("../shoal-common") {
    dependencySubstitution {
        substitute(module("io.github.shoalapps.common:shoal-ui")).using(project(":ui"))
    }
}
```

Explicit substitution is needed because the module is named `ui` but its Maven
artifact is `shoal-ui`. Leave the pinned dependency in place; Gradle substitutes
the local project. Remove this local settings change before sending app changes.
The toolchain matches the apps: wrapper 9.8.2, AGP 9.5.0 with built-in Kotlin,
Compose plugin 2.4.21, JDK 17, compile SDK 37 and min SDK 26. No signing setup is
needed. CI runs `./gradlew :ui:test :ui:assembleRelease`; the card has no pure JVM
logic requiring a separate unit test.

## AI disclosure

This library was mostly made by AI. Claude, from Anthropic, wrote most of the code, the tests and this README. By 28 December
2026 it was credited on 12 of the 15 changes here, and the other three only merged its work.
[calamityCocoa](https://github.com/calamityCocoa) decides what the apps should do. Changes are tested automatically, but nobody has
read every line of the code.
