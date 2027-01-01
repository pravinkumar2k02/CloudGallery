# Cloud Gallery

An Android photo and video gallery that backs up to **your own Telegram account**, encrypting
every file on the device first. Face grouping, if turned on, runs entirely on the device.
Version 1.0.0 was called *Private Telegram Gallery*. 1.1.0 installs over it and keeps its data.

> **Status: not audited.** Backup, restore, encryption and policy logic are covered by
> automated tests against a fake Telegram. The owner uses the app on an Android phone; the
> development network blocks Telegram, so it isn't tested against real Telegram there.
> Never make this the only copy of anything. See [Verification status](#verification-status).

Documentation: [SECURITY](SECURITY.md) · [THREAT_MODEL](THREAT_MODEL.md) ·
[PRIVACY](PRIVACY.md) · [TELEGRAM_SETUP](TELEGRAM_SETUP.md) ·
[RECOVERY_GUIDE](RECOVERY_GUIDE.md) · [THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES.md) ·
[Windows viewer](windows/README.md)

## What the app does

* **Automatic backup** (on by default) uploads every photo and video that has no backup: new
  ones, and ones removed from the backup that are still on the phone. It runs when you open
  the app, and with the app closed as set under *Check for new files* below. It leaves out excluded and
  paused files, files you removed from the upload queue, folders you haven't chosen and files
  over the size limit. With *Manual backup only*, nothing uploads until you tap *Back up now*.
* **Back up while the app is closed** (Settings → Network, battery and storage; on by
  default). On: new photos and videos are backed up with the app closed or the screen off, and
  after the phone restarts. With *Check for new files* on *Right away* (the default), a new
  file is looked for about 5 seconds after it appears (up to 1.5.0, a minute). The app asks
  Android to exempt it from battery optimisation;
  without that, Android may delay the work. Off: backup runs only while the app is on screen,
  and stops part way if you leave it. Nothing can run while the phone is switched off, after
  *Force stop*, or where the phone maker's battery manager blocks it (allow Autostart or
  unrestricted battery use there). Up to 1.3.1, a photo taken after you swiped the app away
  often waited until you opened the app.
* **Check for new files** (Settings → Network, battery and storage → Automatic backup; since
  1.8.0). It sets how often the closed app looks for new photos and videos, for backup and for
  face grouping. *Right away* has Android wake the app a few seconds after each change: the
  quickest, and the hungriest for battery, especially on a phone where photos or videos are
  added all day. The other choices (every 15 or 30 minutes, every hour, 3, 6 or 12 hours, or
  once a day) turn that wake-up off and look on a timer instead, so a new file waits until the
  next check or until you open the app, which always looks at once. Android never runs a
  repeating job more often than every 15 minutes and may run it late in Doze or battery saver.
  With *Right away*, the app also looks every 6 hours in case Android missed a change; this
  replaces the old *Periodic check* switch.
* **Group faces while the app is closed** (People → face grouping options; on by default). On:
  new photos are grouped with the app closed or the screen off, a long run shows a
  notification, and an interrupted one carries on. Off: faces are grouped only while the app is
  on screen. The same Android limits as for backup apply.
* **Merging or deleting a group:** open it and tap *Merge into…* or *Delete group*, without
  selecting its faces. On the People tab, long-press a group to do the same; with several
  selected, *Merge* joins them and the bin deletes them. Photos are never deleted.
* **Correcting faces:** open a group, long-press a wrong face and tap *Not this person*. The app
  asks who it is: another group, someone new, or not sure (which only takes it out). Later
  grouping keeps your answer.
* ***Back up now*** checks the phone again and queues everything without a backup, including
  files you removed from the upload queue. It then says what it queued, or why nothing was.
* **Backup-size limit** (Settings → Network, battery and storage): only photos and videos at
  or below the limit are backed up (1 MB = 1,048,576 bytes; the default is no limit). The
  size is checked again just before encryption. Larger files show *Skipped: exceeds backup size
  limit*, not an error. A file whose size can't be determined is never uploaded silently; it's
  listed under *Needs attention*. After you raise the limit, *Re-evaluate skipped files*
  queues the ones that now fit.
* **Photos and Videos show the whole library:** the files on the phone plus every backup that
  has no copy on it, each file once. A crossed-out phone marks one you deleted from this phone;
  a cloud marks one that is only in the backup for another reason (such as from a previous
  phone). Opening one shows its thumbnail at once, then quietly downloads and decrypts the
  original; words appear only if the connection needs your permission or something fails.
  Selecting them offers *Restore to device* and *Delete only from backup*. They're left out of
  these tabs while *require authentication to restore* is on.
* **Thumbnails are kept ready.** While a backed-up file is still on the phone, its thumbnail is
  made from that file, so deleting it later shows it at once. Missing ones are fetched from
  the encrypted backup four at a time: the newest 200 on any connection your settings allow,
  the rest on unmetered Wi-Fi, and whatever you scroll to first. They're kept in private app
  storage (at most 500 MB) until their backup is deleted.
* **A scroll handle** appears at the right edge of long grids. Drag it to move through the
  library; it shows the month (or the size, letter or length, following the sort order).
* **Your backup doesn't depend on the originals.** Delete a file from the phone and its backup
  stays, and can be viewed or restored.
* **Load from Telegram** brings this phone's index fully up to date: every encrypted index
  with its albums, a check that Telegram still has each file, and encrypted thumbnails for the
  newest items. It never downloads whole photos or videos. It resumes where it stopped.
* **Recovery scan** compares the phone, the index and Telegram, and sorts everything into
  *Protected*, *Deleted from device*, *Missing from Telegram*, *Discovered in Telegram*, *Not
  backed up* and *Unrecoverable*, offering only actions that can succeed. You can cancel it at
  any point, resume it later, or start again. It never marks an unchecked item as missing.
* **Both keep running with the screen off**, in a foreground service with a *Cancel* action.
* **Files added from the PC** are listed by themselves. The Windows viewer's upload sends encrypted
  parts only, no index. While the app is open and, if backup may run with the app closed, while it
  is closed, the phone reads the chat messages newer than its last look, opens one part of each
  file it doesn't know with its own key, adds those whose parts are all there, and puts them into
  the next index it publishes. A file whose parts are still arriving is waited for; another
  backup's files, deleted files and damaged ones are left alone. The switch is *Find files added
  from the PC* under *Network, battery and storage → Automatic backup* (on by default); with it
  off, *Recovery scan* still finds them. **How often it looks is yours to set** right under that
  switch, separately for the app open (from 10 seconds to an hour; starts at 15 seconds, so a new
  file shows up within about half a minute) and the app closed (from 15 minutes, which is the
  least Android allows, to 7 days; starts at one hour). Each has quick choices or any number in
  seconds, minutes or hours, and a change takes effect at once.
* **Video player:** full screen, with play/pause in the middle between 10-second buttons.
  Double-tap either half to skip 10 seconds; each further quick tap adds 10 more. Swipe up or
  down on the left half for brightness and on the right half for volume. The *aspect ratio*
  button steps through VLC's choices (best fit, fit screen, fill, 16:9, 4:3, 16:10, 2.21:1,
  2.35:1, 2.39:1, 5:4 and original size); hold it to pick from a list. The choice is kept for
  later videos. *Audio and subtitles*
  chooses a sound track or subtitle track, turns subtitles off, or adds an SRT, VTT, ASS or
  TTML file. Subtitles are white with a dark outline and nothing behind them. The controls and
  the system bars hide while playing, and a single tap brings them back.
* **Sorting** on Photos, Videos and album screens: newest, oldest, largest or smallest first,
  or by name, plus longest or shortest where everything is a video. Each of the three keeps its
  own choice, the viewer swipes in the same order, and size sorts show each file's size.
* **Browsing a backup:** tap opens, long press selects, and the checkbox appears only while
  selecting. A backup album shows only its own items.
* **Settings** is on every main screen; Back returns to where you were.
* **App updates** (Settings → App updates, from 1.9.0): *Check for updates* asks GitHub for the
  newest release; if it is newer, *Download and install* fetches the APK, checks its size and
  SHA-256 against the release, checks that it is this app, newer, and signed with the same key
  as the installed one, and only then hands it to Android's installer, which asks you to
  confirm. An optional daily check only shows a notification; nothing downloads without your
  tap. No GitHub account or key is needed: releases are public, and since 1.10.3 the app has no
  place to enter one. The first time, Android asks you to allow this app to install updates.
  Debug builds can check but not install.
* **Windows viewer** ([windows/](windows/README.md)): a portable Rust program that opens the same
  backup on a PC with the same passphrase or recovery key, straight from Telegram or from a
  folder of `.ptg` files. You can select many pictures and save verified copies at once, and add
  pictures and videos from the PC to the backup (the phone lists them by itself; see *Find files
  added from the PC* in its settings). It never changes or deletes what is already in the backup.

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
  backup/    queue repository, engine, upload supervisor, catalog sync, albums, WorkManager workers
  sync/      "Load from Telegram" and the recovery scan: checkpointed, cancellable runs
  preview/   thumbnails of backed-up items, cached only in private cache storage
  restore/   catalog import, restore engine, export, location removal
  faces/     ML Kit detection, LiteRT embeddings, indexer, corrections
  lock/      app lock and BiometricPrompt
  ui/        Compose Material 3, one activity, MVVM view models, navigation
  update/    the in-app updater: GitHub release client, APK verification, PackageInstaller
  di/        Hilt; di/TelegramVariant differs between debug and release
windows/     (Rust)       the Windows viewer; its own workspace, see windows/README.md
  ptg-core      the .ptg format again, in Rust (reader and part writer), tested against files
                the Kotlin code wrote, and the phone's code reads the files it writes
  ptg-telegram  reads the backup chat over MTProto and sends parts to it
  viewer        egui application, Media Foundation video player, DPAPI storage
```

The Android app is deliberately **not** written in Rust: it depends on Jetpack Compose, Room with
SQLCipher, ML Kit, Media3, WorkManager, the Keystore, biometrics and MediaStore, none of which
has a Rust equivalent, so a rewrite could not keep every feature and would risk real backups.
The format code exists in both languages, and the fixtures in `windows/ptg-core/tests/fixtures`
(written by `InteropFixtureTest`, and by the Rust writer in `rust-written/`, read back by
`RustWrittenFixtureTest`) make each side check the other.

Feature modules were not split further. For one app module, the package boundaries above
give the same separation with a simpler build. Platform services sit behind interfaces
(`TelegramGateway`, `MediaSource`, `NetworkStatusProvider`, `DeviceCipher`,
`BiometricAuthenticator`, `MediaExporter`, `FaceDetectorEngine`, `FaceEmbedder`) so that
tests use deterministic fakes.

## How encrypted backup works

1. `MediaStore` scan (or the system photo picker) records items; changes are detected from
   size, modification time and generation. Items over your size limit, or of unknown size,
   are marked skipped instead of being queued.
2. For each queued item the engine streams the original to compute SHA-256 and per-part
   hashes, and checks the real size against the limit. Identical content already backed up
   is linked, not uploaded again. Changed content becomes a new version.
3. One **part** at a time (256 MiB of plaintext by default) is encrypted into private
   storage in 1 MiB authenticated chunks, with a fresh data key per part. The part hash must
   match, otherwise the item changed and is replanned. The first part's encrypted header
   also carries a small thumbnail (at most 30 KB, padded to a fixed length so its size says
   nothing about the picture), so a preview needs only the start of that part.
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
* In the background, TDLib is kept offline unless uploads are allowed or work you started (a
  load, a recovery scan, a download or a preview) is running. That work gets only the
  connections your settings allow, or the one you allowed for that run.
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

* **Still photos only** (JPEG, PNG, WebP, HEIC, HEIF and other still images). Videos, screen
  recordings and animations never enter face grouping: the media query asks only for still
  image types, the file's type is checked again before it's decoded, and the indexer refuses
  anything else. Face data that 1.0.0 took from videos is deleted when you update.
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
  ML Kit's face detector reports no confidence score.
* Analysis starts by itself (it pauses on low battery, heat and battery saver), with the app
  closed too unless you turn that off, and *Analyse now* on the People tab starts it at once. Versions up to 1.2.0 stopped finding faces after
  their first run; 1.3.0 analyses the affected photos again, keeping groups and names.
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
* Android 15+ limits `dataSync` foreground services (backup, and long face-grouping runs) to
  about 6 hours in 24. WorkManager stops
  the service when the limit is reached; after that, backup continues in the shorter
  background windows Android allows and resumes at the last confirmed part. A very large
  first backup can therefore take more than a day.
* Load from Telegram and the recovery scan run as foreground work too, so they continue with
  the screen off; the same limits apply, and an interrupted run continues from its last saved
  step.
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
* Backups made by 1.0.0 have no embedded thumbnail. Small photos (up to 5 MB) get a preview
  by downloading the whole file when they're shown, and the decrypted copy is deleted
  straight away. Videos and larger photos show *Load preview* on the backup screens, and a
  plain placeholder on Photos and Videos until opened.
* Videos are played with the phone's own decoders. A sound track in a format the phone lacks
  (often AC-3 or DTS in MKV files) is listed as unplayable.
* Albums, search and People cover only files on this phone.
* The backup screens and an opened backup-only item block screenshots; the Photos and Videos
  grids don't, even though they include backup thumbnails (unless app lock's screenshot
  blocking is on).
* There's no option to keep full-size copies for offline use. Full photos and videos are
  downloaded only when you open or restore them.
* The user interface is English only; strings aren't yet externalised for translation.
* Search covers file, album and folder names, people, type, dates, favourites, backup state
  and video length. There's no object, place, text-in-image or natural-language search.
* Deleting from the backup doesn't remove local items. While automatic backup is on, it
  uploads the ones still on the phone again at its next run, so to keep one out, exclude it
  from backup first. "Delete all Telegram backups" turns automatic backup off.
* Neither automatic backup nor "Back up now" asks Telegram anything. A file deleted inside the
  Telegram app counts as backed up until a check of recent uploads or a recovery scan notices.
* Changing the destination chat affects new uploads only.
* Excluding an item doesn't delete an existing backup of it.
* On the Android emulator, swiping from one video straight to another can leave the picture
  black (1.1.1 does the same there); opening it from the grid works. Not checked on a phone.
* Two devices writing the same vault at the same moment can each publish an index; the
  newest-sequence merge reduces, but doesn't eliminate, the risk of a missed entry. The
  recovery scan finds the files.
* App size: about 108 MB for the universal release APK, mostly native libraries. Publish an
  Android App Bundle so each device downloads one architecture.

## Verification status

Recorded on Windows 11 with JDK 21. Details and the 1.1.0 acceptance checklist are in
[DELIVERY_REPORT.md](DELIVERY_REPORT.md).

**1.11.0 (a password for the Windows program):** *Settings → Security* can set a password that
the Windows program asks for when it opens. It also encrypts what the program saves on the PC, so
deleting the password file doesn't open the gallery. 13 new Rust tests cover wrong passwords,
changing it and turning it off, a deleted, swapped or damaged password file, a change that was
interrupted, files written while the password changes, and a forgotten password. The steps were run
in the real window on the demo backup; **not tried with a real Telegram sign-in**. *Keep this PC
unlocked* can now also be switched on in the settings (ticking it there did nothing before). The phone
app only got the new version number.

**1.10.3 (updates without a GitHub key):** the repository is public, so *App updates* reads the
newest release directly and downloads the APK from its public address. The access token field is
gone, and a token saved by 1.9.0 to 1.10.2 is erased when the app starts. New tests check that no
account, key or cookie is sent on any request, that the old token is erased and other secrets are
kept, and that the screen asks for no text. The updater's own code was also run once on the PC
against the real GitHub: it found v1.10.2 and downloaded its APK with the right checksum. **Not
done:** installing an update through Android's installer on a physical phone. The Windows program
only got the new version number, so that the APK and the Windows zip carry the same one.

**1.10.2 (the new logo):** the phone's launcher icon is now the Cloud Gallery logo (a cloud holding a
picture, with the padlock of the encrypted backup; `branding/` has the SVG and PNG masters), as an
adaptive icon with a one-colour version for Android 13 themed icons; the Windows program has the same
logo on `cloudgallery.exe`, in its title bar and in the taskbar. 6 new tests (`LauncherIconTest`) draw
the real icon resources and check the colours, that everything stays inside the 72dp circle every
launcher mask leaves visible, and the gaps of the themed version; previews (round, rounded square,
themed) are written to `app/build/launcher-preview/`. How the icon looks on a real launcher was not
seen; the previews come from Android's own graphics code under Robolectric.

**After 1.10.2, the Windows program only (the v1.10.2 zip was rebuilt):** the loading screens are
for the first start only. The program keeps the list of the backup's files (`data\file-list.bin`,
protected by Windows) and later opens the gallery from it, then fetches new uploads and applies a
newer index from the phone behind the open window. The thumbnail size slider has a small round
handle. A test opens the same gallery from a saved list with every backup file deleted, and the
steps were run in the real window on the demo backup; **not tried on a real Telegram account**.

**1.10.1 (the phone changed; the Windows program only got the new version number, with the same code as the rebuilt 1.10.0 zip):** the phone looks for files added from
the PC every 15 seconds while the app is open (it was every 4 minutes with a 3 minute minimum), so
they show within about half a minute, and the times for the open and the closed app are settings
(*Network, battery and storage → Automatic backup*): from 10 seconds to an hour open, from 15
minutes to 7 days closed (starts at one hour; it was 6 hours), with quick choices or any number.
A changed time takes effect at once. Its 7 new tests (`LookTimingTest`) check what is accepted
and refused, that a damaged settings file cannot make the look race or stall, that the shortest
time is not swallowed by the finder's own pause, and the editor itself (only a valid time can be
saved; quick choices and *back to the default* apply at once).

**1.10.0 (published as v1.10.0):** the Windows viewer gained multi-select saving,
uploading pictures and videos from the PC, a month bubble on its fast-scroll handle, waiting out
Telegram's "wait N seconds" limit instead of stopping with an error, and a more interactive
toolbar (Upload menu, Select count, Settings, thumbnail size with Ctrl + mouse wheel); the phone
app gained *Find files added from the PC*. After that release the Windows viewer was changed again
(a finished upload shows a short popup instead of a window in the middle of the screen, unless
something failed; thumbnails load up to 16 at a time from Telegram, with the next two screens
fetched ahead and a pause while Telegram asks for patience; the zip in the release was rebuilt).
The Rust workspace's 126 tests pass (`ptg-core` 33,
`ptg-telegram` 16, viewer 77; one more `ptg-core` test is `#[ignore]`d because it regenerates
fixtures) and `cargo clippy --workspace --all-targets` is clean. The phone app's 257 JVM tests
(387 Kotlin tests in all: `core-common` 81, `core-crypto` 49 with 2 skipped as before) pass (12 new
in 1.10.0's `NewUploadsTest`: a PC-style upload is listed with no secret, the parts
the Windows program's own writer produced (the checked-in fixtures) are listed and match their
recorded size and SHA-256, a multi-part one only once its last part arrives, a second look reads nothing again, a look pauses
for a flood wait or a lost connection and carries on, another backup's files are left alone, and a file sent from the PC is listed by the time the open app looks again);
`assembleDebug` and the signed `assembleRelease` build (which checks the dependency wiring),
`apksigner` shows the release APK carries the same certificate as 1.9.0 (SHA-256 starting
`6672edf4`; versionCode 17, versionName 1.11.0), and release lint has no errors (the same two old
warnings). `RustWrittenFixtureTest` in `core-crypto` has the phone's own reader open and fully
decrypt the `.ptg` parts the Rust writer produced, including multi-part and empty files.
Run on Windows 11: selecting three pictures and saving them wrote the three files (the tests
check them byte for byte); uploading pictures and a video to a *folder* showed them in the
gallery, skipped a duplicate, and Cancel, and closing the window mid-upload, both left the folder
exactly as it was; the toolbar was checked by screenshot at a wide, the default and a narrow
window (labels, the Upload menu, the Select count, the upload progress on its button, the size
buttons, Ctrl + mouse wheel zoom, Ctrl+, for Settings); uploading two pictures to a folder showed one
"Upload successful" popup, no window and no second "new items" popup, and the pictures in the grid.
**Not done:** uploading to a real Telegram
chat, how fast thumbnails now load from the real Telegram (the scheduling rules are unit tested, the
speed was not measured against the service), and the wait for Telegram's limit against the real service (the retry rules are unit
tested, and the loading screen's wait note was not seen with a real limit), and the phone
listing PC uploads on a real phone, and how the new timing fields look on a real phone's screen (they
are tested through Compose under Robolectric, not seen on a device) (the tests use a fake Telegram; the parts come from the
phone's own code or from the Windows writer's fixtures, not from a real upload through Telegram).

For **1.9.0** (the Windows viewer and in-app updates), all 362 Kotlin JVM tests pass (app 232,
`core-common` 82, `core-crypto` 48, 2 skipped as before), Android lint is clean, and the signed
release APK carries the same certificate as earlier releases. The Rust workspace's 56 tests pass
(`ptg-core` 25, of which 15 read files the Kotlin code wrote; `ptg-telegram` 4; viewer 27) and
`cargo clippy` is clean. The Windows program was run on Windows 11: the sample vault opened with
its passphrase, thumbnails, the viewer and a sample video; clips with 90, 180 and 270 degree phone
rotation were checked with the player run without a window; and the portable zip started from an
empty folder. **Not done:** signing in to Telegram
from the Windows program (it needs your `api_id`, `api_hash` and a login code), and installing an
update through the Android installer on a physical phone.

For **1.8.0** (*Check for new files*), the 209 app JVM tests pass, including new ones for the
choices, the timer each one sets, and the scheduler calls when the choice changes; `core-common`
and `core-crypto` were not changed or re-run. The debug build with the fake Telegram, offline on
an Android 16 emulator: the new settings section shows, the choice is kept, and Android's job
list holds the new-photo wake-up (5 s delay, 30 s at most) with *Right away* and no longer holds
it with *Every hour*. The repeating timed job itself wasn't seen there, because the fake wasn't
set up for cloud backup, and a timer is only scheduled when there is something to back up. How
much battery each choice saves, and the timed runs on a physical phone, are untested.

For **1.7.0** (merging and deleting whole face groups), all 325 JVM tests pass (app 207,
`core-common` 73, `core-crypto` 45). The signed release APK, offline on an Android 16 emulator
and updated from 1.6.0: one group was merged into another from its own screen, and one was
deleted after a long press on the People tab, leaving the photos. Not tried on a physical phone.

For **1.6.0** (clear subtitle background, 5-second pickup of new files, face grouping with the
app closed and the *Not this person* choices), all 319 JVM tests pass (app 202, `core-common`
72, `core-crypto` 45). The signed release APK, offline on an Android 16 emulator and updated
from 1.5.0: the sample video's subtitles show with no box; the closed app woke about 4 to 5
seconds after a new photo was added; with the battery exemption granted, 150 added photos were
analysed with the app closed under the progress notification; *Not this person* moved a face to
the chosen group. An upload after the shorter delay wasn't run there (never signed in), and
grouping with the new switch off is covered by tests only. Not tried on a physical phone.

For **1.5.0** (aspect ratios in the video player), 308 JVM tests pass (app 194, `core-common`
69, `core-crypto` 45). The signed release APK, offline on an Android 16 emulator with the
Matroska sample video: every aspect choice, the list, turning with 4:3, the choice kept after
an app restart, and an embedded subtitle track in *Fit screen*. Not tried on a physical phone.

For **1.4.0** (backup while the app is closed), all 295 JVM tests pass (app 189,
`core-common` 61, `core-crypto` 45). On an Android 16 emulator with the fake Telegram:
the missed upload was reproduced on 1.3.1; with 1.4.0 a photo added with the app swiped away
and the screen off was uploaded about a minute later; after delivering the restart broadcast
with no jobs scheduled, a waiting photo was uploaded without opening the app (the real reboot
couldn't be completed on this emulator, which killed the app while the system was still
overloaded); with the setting off nothing was uploaded until the app was opened. Not tried on a
physical phone or against real Telegram.

For **1.3.1** (faster previews of backup-only items and silent opening), all 290 JVM tests
pass (app 184, `core-common` 61, `core-crypto` 45). The changed behaviour was checked on an
Android 16 emulator with the fake Telegram, and the release APK was launched there offline.
Load times against real Telegram haven't been measured.

For **1.3.0** (face grouping fix, brightness and volume swipes, audio and subtitle choice,
backup-only items on Photos and Videos, and the scroll handle), all 278 JVM tests pass (app
172, `core-common` 61, `core-crypto` 45). Checked on an Android 16 emulator:

* **Release build, offline.** The face grouping failure was reproduced on the published 1.2.0.
  A 1.3.0 build installed over it then analysed the photos 1.2.0 had skipped (public-domain
  NASA portraits); only the viewer changed after that build. The final APK was launched on a
  fresh install: face grouping, video playback, the track list and an embedded subtitle track.
* **Fake Telegram.** Deleting files from the phone (one with an identical copy left, which
  isn't shown twice), opening a backup-only photo and video, fetching thumbnails again after
  clearing them, restore to device, delete from backup, brightness and volume swipes, the
  Matroska project's multi-track sample, an added SRT file, and the scroll handle.

Device tests and the full lint run weren't repeated.

For **1.2.0** (new video player, sorting, and a viewer crash fix), all 155 app JVM tests and 61
`core-common` tests passed before the crash fix, which was checked on the emulator. With the
fake Telegram on an Android 16 emulator, the player in portrait and landscape (double tap,
full screen, swiping between videos), sorting, and adding photos while one was open were
checked by screenshot. The release build's lint check passes; the 1.2.0 release APK was
built and inspected, but not launched. The full lint run, device tests and the checks below
were done on 1.1.0 and not repeated.

| Check (1.1.0) | Result |
|---|---|
| JVM unit, migration and screen tests | **254 pass**: core-common 60, core-crypto 45, app 149 |
| Android lint, all three modules | No issues |
| Device tests, Android 16 emulator, offline | **21 of 21 pass** |
| Fake Telegram on Android 15 (16 KB pages) | Upgrade from 1.0.0 with real data, deleted-original preview and restore, recovery scan with the screen off, cancel and resume, video player in both orientations |
| Signed release APK, Android 16, offline | Installed over the published 1.0.0, launched; main screens and Diagnostics checked (TDLib loads), no crashes |

On the Android 15 emulator, which uses Google's experimental 16 KB-page image, the first full
device-test run passed 20 of 21 (the failure was a clean-up bug in the test, since fixed) and
the UI tests then passed 9 of 9. The image also crashed natively three times (its system UI,
once inside the app's just-in-time compiled code, and finally Android's system process), so the
final full run was on Android 16.

1.0.0's layout checks across window sizes weren't repeated for 1.1.0's new screens. They were
checked on one 360×800 dp phone, and the video player at five sizes in tests.

**Gaps. Treat these as untested:**

* **Real Telegram:** sign-in, upload, download, deletion, private-chat checks and flood waits.
  The release APK was never signed in, and neither was the Windows viewer: its Telegram login
  and download are untested, while its reading and decryption are tested against files written
  by the Android code.
* **The in-app updater against GitHub and a real installation.** The release client, checksum,
  redirect and token handling are tested against a local server, and the version, asset and
  signer rules by unit tests, but the Android installer hand-over has not been run on a phone.
* Physical phones, TalkBack, a real biometric prompt, and process kill or reboot on a device
  (resume logic is tested on the JVM).
* Face grouping accuracy: tried only on a handful of studio portraits of five people.
* AC-3, DTS and picture-based subtitles, and any video files besides the samples above.
* Scale: no test with a large real library or multi-gigabyte videos. Constant-memory
  streaming is tested with 64 MiB of generated data.

## Install the release APK

From 1.9.0 on, an installed app can update itself: Settings → App updates (see above). The first
install, and the Windows viewer (`CloudGallery-Windows-<version>-portable.zip`), come from the
Releases page.

Download the APK from the repository's Releases page and open it on the phone (allow
installing from your browser or file manager when asked). Then enter your own Telegram API
ID and hash in the app; none are built in. It's signed with the same key as 1.0.0, so it
installs over earlier versions: your settings, keys and backup index are upgraded in place.
From 1.1.1, automatic backup uploads files you removed from the backup that are still on the
phone, so before updating, exclude any you want to keep out. Restored copies
go back to their original folder (such as `DCIM` or `Pictures`) when Android allows it.
Otherwise they go to `Pictures/CloudGallery` or `Movies/CloudGallery` (1.0.0 used a
`PrivateTelegramGallery` folder there). Signing key fingerprint (SHA-256):
`66:72:ED:F4:0D:6D:6A:1F:4B:84:30:55:6C:A8:D1:92:C8:93:0A:05:52:DA:46:8D:C1:C2:EA:B9:4B:BB:5A:AF`
