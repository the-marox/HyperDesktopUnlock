# AGENTS.md

Rules for coding agents (and humans) working on HyperDesktop Unlock. Read this before
changing code, opening a pull request or publishing a build.

The maintainer is mau (@the-marox) and writes in Italian. Code comments are in Italian;
README, release notes and commit messages are in English.

## What this is

An LSPosed / Xposed module (classic Xposed API 82, `compileOnly`) that turns a USB-C
DisplayPort monitor on Xiaomi HyperOS 4 (Android 17) into a separate desktop display
instead of a mirror, plus desktop extras (SmartDock as launcher, touchpad, Alt+Tab,
shortcuts, floating windows on the monitor, monitor auto-dim).

- Reference device: Xiaomi 15 (`dada`), HyperOS OS4.0.8.0, 4K monitor, SmartDock.
  There are **no device/model checks** in the code; keep it that way.
- `applicationId` is `io.github.the_marox.hyperdesktop` (LSPosed module repo name).
  The Java package / `namespace` stays `io.maurizio.hyperdesktop`. Do not rename either.
- LSPosed scope: System Framework (`android`), System UI, Settings
  (`@array/xposed_scope`).

## Layout

```
app/src/main/java/io/maurizio/hyperdesktop/   all module code (one flat package)
app/src/main/assets/xposed_init                entry point: io.maurizio.hyperdesktop.MainHook
app/src/main/res/values{,-it,-zh-rCN}/         UI strings: English, Italian, Simplified Chinese
hiddenapi/                                     compile-only stubs of hidden Android APIs
tests/<Name>Test.java                          plain-JDK tests (no JUnit, no Android)
release-notes/<tag>.md                         notes used by CI for each GitHub release
releases/HyperDesktopUnlock-vX.Y.Z.apk         signed APK of every STABLE release
.github/workflows/build.yml                    the only way to build
```

Key classes:

- `MainHook` dispatches by process (`android`, `com.android.systemui`,
  `com.android.settings`) and installs every hook through `safe(name, ...)`.
- `Prefs` holds every preference key (`K_*`) and default (`D_*`). Hooks read them via
  `XSharedPreferences` (re-read at most once a second, no reboot needed). `SettingsActivity`
  writes them.
- `ModuleState.enabled()` is the master switch: with it off, every hook must let HyperOS
  behave as stock. Hooks stay installed; only their effect changes.
- `ModuleControl` handles commands/diagnostics between the app and hooked processes;
  `Diag.mark(name, ok)` + `Diag.summary(...)` produce the `[diag]` line; log with `XLog`.
- Core: `ExternalDisplayGate`, `ConnectDialogHooks`, `SettingsGuardHooks`,
  `MirrorPolicyHooks`, `DesktopModeHooks`. Floating windows: `FreeformLaunch`,
  `FreeformWindows(Ui)`, `FreeformResize`, `FreeformSnap`, `MonitorCaptionInput`,
  `WindowGeometry`. Other features: see README.

## Rules for hooks

1. **Soft-fail.** A new hook is installed in `MainHook` through `safe("short-name", ...)`.
   Inside callbacks, catch `Throwable`, log only the first few failures, and fall through to
   the original behaviour. A missing class or method after a HyperOS update must never
   crash `system_server` or SystemUI, and must never stop the other hooks.
2. Call `Diag.mark("name", ok)` for each feature so the diagnostics report shows it.
3. Respect the master switch: check `ModuleState.enabled()` at the start of every hook
   callback that changes behaviour.
4. **New options are off by default** (`D_* = false`), unless mau explicitly asks
   otherwise. Experimental features go in the matching settings section and say
   "experimental".
5. Never write `Settings.Global/Secure` values that survive the module being disabled
   without restoring them.
6. Hooks run in privileged processes: no network, no new dependencies, no heavy work on
   input or UI threads.

## UI strings

Every user-visible string goes in **all three** files: `values/strings.xml` (English),
`values-it/strings.xml` (Italian) and `values-zh-rCN/strings.xml` (Simplified Chinese),
with the same key. A PR that adds a string to one file only is incomplete.

## Tests

Pure logic (geometry, state machines, retry policies) goes in a class with no Android or
Xposed imports, so it can be tested on a plain JVM. Test file: `tests/<Name>Test.java`
in package `io.maurizio.hyperdesktop`, with `main()` that exits 1 on failure. CI compiles
it together with `app/src/main/java/io/maurizio/hyperdesktop/<Name>.java` only (so
`<Name>.java` must compile on its own) and runs it before the build. Add or update a test
when you change such a class.

## Building

- **Build only through GitHub Actions** (`.github/workflows/build.yml`). Do not build or
  sign locally for anything that will be published, and never commit APKs built outside CI.
- Every push and PR runs the `debug` job: JVM tests + `assembleDebug`, uploaded as an
  artifact. A PR must be green before review.
- The `release` job signs with the secrets `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`,
  `KEY_ALIAS`, `KEY_PASSWORD` in the protected GitHub environment **`release`**. It runs
  only on a push of a `release/v*` branch or a `v*` tag.
- **Never** commit `keystore.properties`, `*.jks`, `*.keystore` or any key material, never
  print secrets in logs, and do not change the signing key: users would have to uninstall.
- Do not loosen the workflow's permissions, the `release` environment or the gradle check
  that refuses a release build without `keystore.properties`.
- A release job that fails on a Maven Central `429` is transient: re-run the failed jobs.

## Versions

- Every PR that changes the app bumps `versionCode` by 1 and `versionName` in
  `app/build.gradle` (patch for fixes, minor for features), compared with `main`.
  Current at the time of writing: `versionCode 246`, `versionName '1.14.0'`.
- Test builds of the same upcoming version share its `versionName`/`versionCode`; only
  the tag suffix changes (`-test1`, `-test2`, ...).
- The release tag must match `versionName` (without the `-suffix`), or CI refuses to publish.

## Pre-releases and releases

The release is created by CI from a branch, not by hand:

1. Write `release-notes/<tag>.md` (English, short: what changed since the previous test
   or stable, and how to test it). Example tag: `v1.14.1-test1`.
2. Push a branch named `release/<tag>`, e.g. `release/v1.14.1-test1`. CI creates the tag
   and a GitHub **pre-release** (any tag with `-`) with the signed APK attached. Without a
   suffix (`release/v1.14.1`) it is a **stable** release.
3. Give mau the direct link to the pre-release (mau installs from the phone; an Actions
   artifact zip is not enough).
4. Stable only, after mau has confirmed the test build works on the device: add the
   signed APK as `releases/HyperDesktopUnlock-vX.Y.Z.apk` and update README if features
   changed. mau publishes the matching release in the LSPosed module repo
   (`Xposed-Modules-Repo/io.github.the_marox.hyperdesktop`, tag `<versionCode>-<versionName>`,
   e.g. `246-1.14.0`).

Do not publish a stable release, merge to `main` or post anywhere public without mau's
explicit OK.

## Pull requests

- Work on a branch, open a PR against `main`; one feature or fix per PR.
- Description: what changes for the user, which options (and their defaults), which
  HyperOS classes/methods are hooked, what was tested on a device and what was not.
- Keep diffs focused: no mass reformatting, no renaming of existing preference keys
  (users' settings would be lost), no new runtime dependencies.
- Update `README.md` (English section and the Italian summary at the end) when a feature
  or option changes.
