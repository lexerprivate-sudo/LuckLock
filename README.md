# LuckLock — block apps for a time you choose (survives restart)

Android app (Java, framework-only — no AndroidX dependencies) that blocks
apps you tick for a duration you choose, and keeps blocking after the
phone restarts. Built in `C:\Users\Rave\Desktop\luck\applock` and modelled
on the mechanism traced from bePresent 1.1.24 in `..\REA_ANALYSIS.md`.

- Package: `com.luck.applock` · minSdk 26 · target/compileSdk 35 · AGP 8.7.3 · Gradle 8.9
- Install/update via **GitHub Releases**:
  <https://github.com/lexerprivate-sudo/LuckLock/releases/latest>
- Release signing cert (SHA-256):
  `8f0e3049aed707f0ed84c4d23f1f54a1ad89c58b0950bec121c1a85cc97cc8e4`
  Every published release is signed with this same key (keystore held in
  GitHub Secrets + an offline backup — never in this repo), which is what
  lets Android install updates in place over the previous version.

## How it works

1. **Pick** apps (launchable apps list) + **duration** (preset 15 min–8 h,
   or custom minutes) + optional **Strict mode**, tap **Start Lock**.
2. Deadline is stored as wall-clock epoch ms in SharedPreferences
   (`LockStore`, committed synchronously): `unlockAt = now + duration`.
3. An exact alarm (`setAlarmClock`) is set for `unlockAt`.
4. `MonitoringService` (foreground, `specialUse`, `START_STICKY`) polls
   `UsageStatsManager` every ~700 ms; if a blocked app comes to the
   foreground it launches `BlockedActivity` (the shield) over it —
   with a tap-notification fallback if Android blocks the background launch.
5. **Restart survival:** `BootReceiver` (BOOT_COMPLETED /
   MY_PACKAGE_REPLACED / TIME_SET / TIMEZONE_CHANGED) re-reads the stored
   deadline, re-arms the exact alarm (alarms are cleared on reboot) and
   restarts the monitoring service. If the deadline passed while the phone
   was off, the lock simply expires.
6. At `unlockAt` the alarm fires, the store is cleared, monitoring stops.
   In Strict mode there is no give-up button until then.

## Build

Requires JDK 17+ (built here with JDK 21), Android SDK 35
(`local.properties` already points at `%LOCALAPPDATA%\Android\Sdk`).

```powershell
$env:JAVA_HOME = "C:\Program Files\Eclipse Adoptium\jdk-21.0.12.101-hotspot"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"
.\gradlew.bat assembleDebug
# APK: app\build\outputs\apk\debug\app-debug.apk
```

Note: on this machine the wrapper's Gradle distribution download timed
out once (slow network); the build above was verified with the locally
cached Gradle 8.9 binary. If `gradlew` stalls on download, just retry —
or open the folder in Android Studio, which uses its bundled tooling.

Verify: `lintDebug assembleDebug` — **passes** (0 errors; intentional
warnings: `commit()` over `apply()` for lock-critical writes, `OldTargetApi`
for staying on targetSdk 35 — see `BlockedActivity` predictive-back note).

## Updating — like the Play Store, via GitHub Releases

Install LuckLock **once** from the latest GitHub Release (below). After
that you never reinstall manually:

1. Push a new tag `vX.Y.Z` → GitHub Actions builds the signed release APK
   and publishes a Release (maintainer steps at the bottom).
2. On launch, LuckLock silently checks
   `api.github.com/repos/lexerprivate-sudo/LuckLock/releases/latest`
   (also: **Check for updates** button on the main screen).
3. If a newer version exists you get a prompt → **Download & install** →
   confirm in Android's installer dialog (one tap; Android requires the
   tap for sideloaded apps — truly silent installs are only possible via
   the Play Store or Device-Owner apps). Allow *"Install via unknown
   apps"* for LuckLock once when first prompted.

Settings/locks survive the update (same package + same signing key).

## Install & first run (phone or emulator)

First install: download `LuckLock-vX.Y.Z-release.apk` from
<https://github.com/lexerprivate-sudo/LuckLock/releases/latest> and open
it on the phone — or from a PC with the phone connected:

```powershell
adb install -r .\LuckLock-v1.0.0-release.apk
```

> ⚠️ If you previously installed a *debug* build, uninstall it first —
> debug and release builds are signed with different keys and Android
> refuses to update across keys.

Then in the app, grant (tap each button — all are special-access settings):

1. **Usage Access** — so LuckLock can see which app is in front. *(required)*
2. **Exact Alarms** — so the unlock fires on time in Doze. *(required to start)*
3. **Notifications** — for the foreground-service notification / shield fallback.
4. **Battery optimisation exemption** — recommended, esp. on aggressive OEMs.

Start a short test lock (e.g. 1 minute, block a harmless app like Calculator),
try to open it → shield should appear. Then reboot the phone/emulator with
the lock still active and try again — the lock must still be in force until
the deadline. `test-reboot.ps1` automates the adb-side checks.

## Known limits (same as bePresent/AppBlock-class apps)

- **Force-stop** disables boot delivery until you open the app again.
- Revoking Usage Access / exact alarms / battery exemption breaks enforcement.
- Uninstalling the app removes the lock (no DeviceAdmin — deprecated).
- A foreground launch of the shield can be rejected by Android 10+
  background-activity-start rules on some OEMs → tap-notification fallback.
- Detection latency is the ~700 ms poll interval.

## Status of verification

- ✅ Compiles clean (`assembleDebug` + signed `assembleRelease`), lint 0 errors
- ✅ APK signature + manifest verified (apksigner, aapt2, REA:
  `rea-evidence-lucklock.json`; release cert SHA-256 in header above)
- ❌ **Not yet run on a device/emulator** — no device was attached and no
  emulator is installed on this machine. Reboot survival and the in-app
  update flow are verified by manifest+code inspection only. Please run
  the reboot test above and report back; fixes (e.g. OEM-specific
  FGS-start quirks) can be made then.

## Layout

```
app/src/main/java/com/luck/applock/
  MainActivity.java       picker + duration + permissions + start/stop
  LockStore.java          persisted wall-clock deadline/blocked set
  AlarmScheduler.java     setAlarmClock unlock alarm
  BootReceiver.java       reboot/update/clock-change re-arm (goAsync)
  AlarmReceiver.java      unlock alarm + exact-permission-granted re-arm
  MonitoringService.java  START_STICKY specialUse FGS, UsageStats polling
  BlockedActivity.java    shield screen (back -> HOME, strict hides give-up)
  MonitoringStarter.java  start/stop helpers with FGS-start failure handling
  UpdateChecker.java      GitHub Releases check/download (in-app updates)
  UpdateInstaller.java    PackageInstaller session install
  UpdateInstallReceiver.java  installer confirmation/success callback
..\pattern\, ..\REA_ANALYSIS.md   earlier REA research + Kotlin blueprint this was built from
```

## Publishing an update (maintainer)

```powershell
# 1. Bump versionCode + versionName in app/build.gradle.kts
# 2. Commit, tag, push — GitHub Actions does the rest:
git add -A; git commit -m "Release v1.0.1"
git tag v1.0.1
git push origin main --tags
```

The `build` workflow (`.github/workflows/build.yml`) lints, builds the
signed release APK using the `LUCKLOCK_*` GitHub Secrets, and publishes a
GitHub Release with the APK attached. Phones then auto-prompt on next launch.

**Never lose the signing keystore.** Without it (or with a different key),
previously installed copies can never update in place again. The keystore
lives outside this repo in `..\applock-release-keys\` (with passwords in
`KEYSTORE-BACKUP.txt`) and encrypted in GitHub Secrets
(`LUCKLOCK_KEYSTORE_B64`, `LUCKLOCK_STORE_PASSWORD`,
`LUCKLOCK_KEY_ALIAS`, `LUCKLOCK_KEY_PASSWORD`).
