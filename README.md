# Private Telegram Gallery

An Android photo and video gallery that backs up to **your own Telegram account**, encrypting
every file on the device first. Face grouping, if turned on, runs entirely on the device.

> **Status: working prototype, not audited.** Backup, restore, encryption and policy logic
> are covered by automated tests against a fake Telegram. **Sign-in, upload and download
> against real Telegram have not been tested** (the development network blocks Telegram).
> Test with unimportant files first, and never make this the only copy of anything.
> See [Verification status](#verification-status).

Documentation: [SECURITY](SECURITY.md) · [THREAT_MODEL](THREAT_MODEL.md) ·
[PRIVACY](PRIVACY.md) · [TELEGRAM_SETUP](TELEGRAM_SETUP.md) ·
[RECOVERY_GUIDE](RECOVERY_GUIDE.md) · [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES.md)

## Requirements

| Tool | Version used |
|---|---|
| JDK | **21** (JetBrains Runtime 21.0.11). JDK 17 should also work. Gradle 8.13 can't run on Java 26 |
| Gradle | 8.13 (wrapper included; distribution checksum pinned) |
| Android Gradle Plugin | 8.13.2 |
| Kotlin | 2.3.21, KSP 2.3.7 |
| Android SDK | Platform **36**, Build-Tools **36.0.0** |
| NDK / CMake | **Not required.** All native code arrives prebuilt |
| Android Studio | Built from the command line only. Use a release that supports AGP 8.13 |
| Device | Android 8.0 (API 26) or later; arm64-v8a, armeabi-v7a or x86_64. Android 15, 16 and 17 are covered by emulator tests (see below) |

Dependency versions are centralised in [gradle/libs.versions.toml](gradle/libs.versions.toml).
They're one compatible set. Many newer AndroidX releases need AGP 9 or compileSdk 37, and the
TDLib wrapper determines the Kotlin version, so upgrade these together. `targetSdk` is 36
for the same reason (the `OldTargetApi` lint check is disabled with that explanation).

## Setup

1. Copy `local.properties.example` to `local.properties` and set `sdk.dir`. Android Studio
   writes it for you. In `.properties` files write the drive colon as `C\:/...`.
2. If the project is in a cloud-synced folder (OneDrive, Dropbox), also set
   `ptg.buildDir` to a local path, because sync clients lock build files.
3. Telegram credentials: easiest to type into the app. See
   [TELEGRAM_SETUP.md](TELEGRAM_SETUP.md), including where `telegram_api_id` and
   `telegram_api_hash` go in `local.properties` and the risks of doing that.
4. Command line only: point `JAVA_HOME` at a JDK 21.

```powershell
$env:JAVA_HOME = "C:\path\to\jdk-21"
```

### TDLib

No TDLib build is needed. The app uses the maintained Android distribution
[`dev.g000sha256:tdl-coroutines-android:18.0.0`](https://github.com/g000sha256/tdl-coroutines)
from Maven Central (Apache-2.0), which bundles TDLib **1.8.70** (commit
`23383aef218a3123f02b744bfa91bde21056a814`, Boost licence) with typed Kotlin bindings. Its
64-bit libraries are 16 KB page aligned. To upgrade, change `tdl` in the version catalog and
check that its Kotlin version is compatible. To avoid trusting a third-party binary, build
TDLib from `github.com/tdlib/td` yourself, then either build the wrapper against it or
implement `TelegramGateway` on your own bindings. Nothing outside
`data/telegram/TdlibGateway.kt` depends on TDLib, apart from the version shown in
Diagnostics.

## Build and run

Run these from this folder. On macOS or Linux use `./gradlew`.

```powershell
.\gradlew.bat :app:assembleDebug            # debug APK (application id app.ptgallery.debug)
.\gradlew.bat :app:installDebug             # install on a connected device or emulator
.\gradlew.bat :app:assembleRelease          # minified release APK (R8)
```

APKs are written under `app/build/outputs/apk/`, or under `ptg.buildDir` if you set it.

**Release signing:** set `ptg.release.storeFile`, `storePassword`, `keyAlias` and
`keyPassword` (see `local.properties.example`). Without them the release APK is unsigned.
Never commit a keystore.

**Fake Telegram (debug only):** set `ptg.fakeTelegram=true`, or add
`-Pptg.fakeTelegram=true`. A red banner marks it, and nothing is backed up. Release builds
hard-code it off and don't compile the fake (`app/src/debug`).

## Tests and lint

```powershell
.\gradlew.bat :core-common:test :core-crypto:test :app:testDebugUnitTest
.\gradlew.bat :core-common:lint :core-crypto:lint :app:lintDebug
.\gradlew.bat :app:connectedDebugAndroidTest   # needs a device or emulator
```

* **JVM tests** use the real engine, Room (via Robolectric), cryptography and restore code,
  with fakes only at the platform edges (media, network, keystore, Telegram, export).
* **Device tests** cover Android Keystore, SQLCipher, the schema migration, Argon2id timing,
  the bundled face model, ML Kit, TDLib's native library (offline only), `MediaStore`,
  location removal, Compose UI flows and a real app launch.
* Some test names state the guarantee they check, for example
  *"wifi only never uploads over mobile data and never lets telegram use it"*.

## Architecture

Three Gradle modules enforce the important boundary: security and policy logic can't depend
on Android.

```
core-common  (pure Kotlin)  domain models, typed errors, backup state machine, network and
                            battery policy, retry rules, TelegramGateway interface, face
                            maths and clustering, search, lock policy, log redaction
core-crypto  (pure Kotlin)  .ptg container, key hierarchy, Argon2id, recovery key, catalog
app          (Android)
  data/      Room (SQLCipher), DataStore, Keystore vault, MediaStore, network, TDLib
  backup/    queue repository, engine, upload supervisor, catalog sync, WorkManager workers
  restore/   catalog discovery and recovery scan, restore engine, export, location removal
  faces/     ML Kit detection, LiteRT embeddings, indexer, corrections
  lock/      app lock and BiometricPrompt
  ui/        Compose Material 3, one activity, MVVM view models, navigation
  di/        Hilt; di/TelegramVariant differs between debug and release
```

Feature modules were not split further. For one app module, the package boundaries above
give the same separation with a simpler build. Platform services sit behind interfaces
(`TelegramGateway`, `MediaSource`, `NetworkStatusProvider`, `DeviceCipher`,
`BiometricAuthenticator`, `MediaExporter`, `FaceDetectorEngine`, `FaceEmbedder`) so that
tests use deterministic fakes.

## How encrypted backup works

1. `MediaStore` scan (or the system photo picker) records items; changes are detected from
   size, modification time and generation.
2. For each queued item the engine streams the original to compute SHA-256 and per-part
   hashes. Identical content already backed up is linked, not uploaded again. Changed
   content becomes a new version.
3. One **part** at a time (256 MiB of plaintext by default) is encrypted into private
   storage in 1 MiB authenticated chunks, with a fresh data key per part. The part hash must
   match, otherwise the item changed and is replanned.
4. The part is uploaded under supervision. It's recorded only when Telegram confirms it.
   After a crash, a part whose confirmation was lost is found again by its random file name
   instead of being sent twice.
5. When all parts are confirmed and re-checked, the item is marked backed up. An encrypted,
   versioned **catalog** is uploaded so another device can rebuild the index.

Interrupted work resumes at the last confirmed part. The app doesn't rely on TDLib resuming
a partly sent file.

## How recovery works, and why a lost secret is fatal

The random vault master key never leaves your device unwrapped. In **recoverable** mode,
copies wrapped by keys derived from your passphrase (Argon2id) and optional recovery key
travel inside each file header and the catalog. A new device needs only the Telegram account
and one secret. In **device-bound** mode no portable copy exists.

There is no developer server or escrow. If you lose the passphrase **and** recovery key (or,
in device-bound mode, this installation), the encryption key can't be rebuilt by anyone.
That is what "only you can read it" means. See [RECOVERY_GUIDE.md](RECOVERY_GUIDE.md).

## How Wi-Fi only is enforced

WorkManager constraints only decide when work **starts**, and "unmetered" can include
cellular. So the app enforces the rule itself:

* **Detection fails closed.** Only a network positively identified as Wi-Fi or Ethernet
  counts. Anything with a cellular transport, and unidentified transports, count as mobile.
* **Before the Telegram client goes online,** the engine evaluates the policy. If blocked,
  nothing connects, and items show why they're waiting.
* **Before each part**, and **continuously during** an upload (network callbacks, a
  periodic re-check, and settings changes), the same evaluator runs.
* On a violation the supervisor **first sets TDLib's network to none**, then cancels the
  upload, which deletes the unsent message.
* In the background, TDLib is kept offline whenever uploads aren't allowed.
* TDLib's message database is disabled, so no unsent-message queue is kept across restarts.
* "Back up now" never overrides the setting. **Manual** mode is also Wi-Fi only unless you
  separately allow mobile data.
* Restores follow the same network choices (including roaming, metered Wi-Fi, Data Saver and
  "pause on mobile data"; the upload size limits don't apply). If your settings rule out the
  current connection, the app asks before using it, for that restore only. Sign-in and
  loading the backup index can use mobile data while you're using the app.

Roaming is off by default. Metered Wi-Fi (for example a phone hotspot) needs a separate
switch. Android Data Saver is respected.

## Face model: origin, licence, limits, privacy

* **ML Kit** only locates faces and landmarks. Its usage-metrics sender is removed.
* Embeddings come from a bundled **MobileFaceNet** TFLite model (5 MB) from an MIT-licensed
  repository that references the Apache-2.0 `MobileFaceNet_TF` project. **Its conversion and
  training data aren't fully documented, and the upstream project's suggested datasets
  (including MS-Celeb-1M derivatives) have serious consent and licensing concerns.** Get
  legal review or replace it before distributing. Details are in
  [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
* **Accuracy has not been benchmarked.** The 0.60 similarity threshold comes from the
  upstream sample. Expect false matches and misses. That's why merge, split, remove, hide,
  delete and rebuild exist. Automatic grouping never moves a face you've placed.
* Quality filtering uses face size, head pose, landmark visibility and sharpness, because
  ML Kit's face detector reports no confidence score. Videos are sampled (at most 20 frames).
* All processing is on the device. Face images aren't stored. Embeddings and names are in
  the encrypted database. Only names and membership, never face data, can go into the
  **encrypted** catalog, and you can turn that off.
* Grouping is off until you accept a disclosure.

## Telegram and Android constraints

**Telegram**
* TDLib reports no maximum upload size through this wrapper, so no limit is hard-coded.
  Parts are 256 MiB and shrink if Telegram rejects the size.
* Flood-wait responses pause all uploads for exactly the requested time.
* Telegram or you can delete messages. The app detects it but can't undo it.
* Old TDLib versions can eventually be refused at sign-in; update the dependency.
* Use must follow Telegram's API Terms. Uploading large libraries may trigger limits.

**Android**
* Background work is scheduled by the system. Periodic runs and new-photo triggers can be
  delayed by Doze, battery saver or manufacturer restrictions. Check **Diagnostics** and the
  battery settings.
* Android 12+ can refuse to start a foreground service from the background. The upload then
  runs in the normal, time-limited background window and continues later.
* Android 15+ limits `dataSync` foreground services to about 6 hours in 24. WorkManager stops
  the service when the limit is reached; after that, backup continues in the shorter
  background windows Android allows and resumes at the last confirmed part. A very large
  first backup can therefore take more than a day.
* Force-stopping the app cancels scheduled work until you open it again.
* Without the media-location permission, Android removes GPS data from the bytes the app
  reads, so backups lack it. Photo-picker items are also location-redacted. This is
  recorded in each item's encrypted metadata. Granting the permission later doesn't
  re-upload unchanged items.
* With "selected photos" access, items you didn't select are marked inaccessible, never
  treated as deleted.

## Known limitations

* No live Telegram testing (see above). TDLib's private-chat eligibility check, flood-wait
  formats and upload cancellation haven't been exercised against Telegram's servers.
* On very short screens (seen at 568×320 dp, a small phone in landscape, with the fake-mode
  banner taking extra height) the open keyboard hides the sign-in and passphrase fields.
  Rotate to portrait to type.
* The real biometric prompt hasn't been tested with enrolled biometrics.
* The restore browser shows thumbnails only for items still on the device or already
  downloaded, because no thumbnails are uploaded.
* The user interface is English only; strings aren't yet externalised for translation.
* Search covers file, album and folder names, people, type, dates, favourites, backup state
  and video length. There's no object, place, text-in-image or natural-language search.
* Deleting from the backup doesn't remove local items, and removed items aren't uploaded
  again unless you tap "Back up now".
* Changing the destination chat affects new uploads only.
* Excluding an item doesn't delete an existing backup of it.
* Two devices writing the same vault at the same moment can each publish an index; the
  newest-sequence merge reduces, but doesn't eliminate, the risk of a missed entry. The
  recovery scan finds the files.
* App size: about 108 MB for the universal release APK, mostly native libraries. Publish an
  Android App Bundle so each device downloads one architecture.

## Verification status

Recorded 2026-12-01 on Windows 11 with JDK 21. Details and the acceptance checklist are in
[DELIVERY_REPORT.md](DELIVERY_REPORT.md).

| Check | Result | Which code it covers |
|---|---|---|
| JVM unit and integration tests | **165 pass**: core-common 48, core-crypto 38, app 79 | All logic. Run before the last two layout-only changes |
| Android lint, all three modules | 0 issues | **An earlier build.** Not re-run on the final code (only the release build's fatal-issue check) |
| Device tests, Android 17 (API 37) emulator, offline | 21 pass | **An earlier build.** Not re-run on the final code (the test sources still compile) |
| Screen layouts, fake Telegram, Android 15 emulator with 16 KB memory pages | Checked, see below | Successive builds on the way to the final one |
| Signed release APK | Builds; contents inspected | Final code. **Never launched** |

**Layouts checked on Android 15:** 360×800 dp (every screen, including sign-in and encryption
setup with the keyboard open), 320×568, 360×800 at 200% text, 673×841 (unfolded foldable),
1280×800 tablet landscape in dark mode, and 800×360 landscape with a camera cutout. The
800×360 check used the previous side rail; the final compact rail was seen only at 568×320.

**Gaps. Treat these as untested:**

* **Real Telegram:** sign-in, upload, download, deletion, private-chat checks and flood waits.
* **The release (R8) APK at run time.** Minification can break behaviour that works in debug.
* **Android 16** was not run. Android 15 and 17 were run only as described above.
* TDLib, the face model and ML Kit were not loaded on the 16 KB-page device. Their
  libraries' 16 KB alignment was checked statically.
* Physical phones, TalkBack, a real biometric prompt, and process kill or reboot on a device
  (resume logic is tested on the JVM).
* Face grouping accuracy: no face photos were used.
* Scale: no test with a large real library or multi-gigabyte videos. Constant-memory
  streaming is tested with 64 MiB of generated data.

## Install the release APK

Download the APK from the repository's Releases page and open it on the phone (allow
installing from your browser or file manager when asked). Then enter your own Telegram API
ID and hash in the app; none are built in. Signing key fingerprint (SHA-256):
`66:72:ED:F4:0D:6D:6A:1F:4B:84:30:55:6C:A8:D1:92:C8:93:0A:05:52:DA:46:8D:C1:C2:EA:B9:4B:BB:5A:AF`
