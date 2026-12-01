# Delivery report: Cloud Gallery 1.1.0

Recorded 2026-12-01. For developers and reviewers. 1.0.0 was called *Private Telegram
Gallery*. The 1.0.0 report is in the repository history.

**Status:** the project builds, 254 JVM tests and 21 on-device tests pass, lint reports no
issues, and all 26 acceptance criteria are met in automated and emulator checks against a
**fake** Telegram (section 16 says where a check was simulated or by review). **It has never
signed in to, uploaded to or downloaded from real Telegram**, which is blocked on the
development network. Treat it as a pre-release: test with unimportant files and keep other
copies.

## 1. Root cause of each reported issue

Line references are in [docs/ROOT_CAUSES-1.1.0.md](docs/ROOT_CAUSES-1.1.0.md), recorded
against 1.0.0 before any code changed.

| Issue | Root cause | Fix |
|---|---|---|
| Videos were face-grouped | The indexing query selected every available item, and the indexer had a video branch that sampled up to 20 frames. No MIME check, so animated GIFs were analysed too | Stills only, checked three times (section 16, items 1 to 3) |
| Settings missing on most pages | No shared top bar; only Photos and Backup added a button, and People's gear opened face options | One Settings action in the shared top bar |
| No maximum backup file size | The feature didn't exist | Section 4 |
| Deleted originals showed blank backups | Restore thumbnails came only from a local file URI, and no thumbnail was uploaded or created. A tap only selected, so the item couldn't be opened either. The database record itself survived | Section 5 |
| "Load from Telegram" was incomplete | It ran in a screen's coroutine, so it died with the screen or process. It read one index, fetched no previews, didn't check that messages still existed, ignored the network settings and never updated known entries | Section 6 |
| Recovery scan didn't find or classify missing files | It only added index entries missing from the database and compared nothing with the phone or with Telegram | Section 7 |
| Recovery scan stopped with the screen off | (1) With the screen off the app is in the background, where it took Telegram **offline** unless an automatic upload would be allowed, which is never in Manual mode (nor on mobile or metered Wi-Fi with Wi-Fi only). Reproduced in a test. (2) The scan ran in a screen's coroutine with no foreground service or wake lock | Foreground work, plus network leases that keep Telegram connected while work the user started is running |
| Recovery scan couldn't be cancelled | No control, no saved progress, no unique work | Section 7 |
| Tapping a Restore item only selected it | A tap opened only items already downloaded; otherwise it toggled selection. Reproduced on an emulator | Section 8 |
| A Restore album showed all media | Albums weren't stored: the screen filtered by the album's **display name**, so same-named folders merged, and items without a folder name fell into one "Other" group. With a single source folder or no folder names, that "album" was everything. Not reproduced with distinct folder names | Section 9 |
| Volume bar overlapped the player controls | Two stacked control systems: Media3's built-in controller inside the video view and a separate row below it with no gap, hidden independently. Measured on an emulator | Section 10 |

**Found while testing 1.1.0, fixed before release:**

* *Re-evaluate skipped files* could queue nothing: raising the limit with automatic backup off
  cleared the skip without queueing, and the button's own rescan did the same for files whose
  size became known. Lifted skips are now remembered until queued.
* A copy of a backed-up file linked into a second album didn't mark the index for upload, so
  other devices wouldn't see that membership.
* A load, a recovery scan and a backup upload shared one download folder for index files, and
  each could delete another's file. Index downloads now run one at a time.
* Material 3 sliders report accessibility bounds 10 dp wider than they're drawn, which
  overlapped neighbouring buttons by 2 dp. The sliders now have extra side padding.
* On the emulator: outlined buttons were barely visible on the black viewer; the video was
  tiny in landscape; the viewer still said *Deleted from device* after restoring; a scan
  cancelled early claimed the phone's files couldn't be checked without media access; a run
  waiting for a network said *Connecting to Telegram*; and counts read "1 items".

## 2. Modified and new files

41 new, 71 modified, 1 deleted since 1.0.0 (commit `5cab494`).

```text
NEW
app/schemas/app.ptgallery.data.db.PtgDatabase/  3.json
app/src/main/java/app/ptgallery/
  backup/        BackupAlbums.kt, SizeLimitActions.kt
  data/db/       Migrations.kt
  data/network/  NetworkLeases.kt
  preview/       PreviewLoader.kt, Thumbnails.kt
  sync/          RecoveryEngine.kt, RemoteTaskControl.kt, RemoteTaskEngine.kt,
                 RemoteTaskStarter.kt, SyncEngine.kt
  ui/common/     AppBars.kt, RemoteTaskText.kt
  ui/restore/    BackupBrowserViewModel.kt, BackupGrid.kt, BackupItems.kt, RecoveryScreen.kt,
                 RecoveryViewModel.kt, RestoreAlbumScreen.kt, RestoreViewerScreen.kt, SyncCard.kt
  ui/settings/   SizeLimitSection.kt
  ui/viewer/     VideoControls.kt, VideoPlayer.kt
app/src/testDebug/java/app/ptgallery/
                 BackgroundNetworkTest.kt, BackupBrowsingUiTest.kt, CloudSyncTest.kt,
                 MigrationTest.kt, RecoveryScanTest.kt, RestoreViewModelTest.kt,
                 SettingsEverywhereTest.kt, SizeLimitTest.kt, VideoPlayerLayoutTest.kt
core-common/src/main/kotlin/app/ptgallery/common/
                 backup/BackupSizeLimit.kt, faces/FaceSourcePolicy.kt,
                 gallery/BrowserSelection.kt, recovery/RecoveryClassifier.kt
core-common/src/test/kotlin/app/ptgallery/common/    CloudGalleryRulesTest.kt
core-crypto/src/test/kotlin/app/ptgallery/crypto/    CatalogExtensionsTest.kt
docs/            ROOT_CAUSES-1.1.0.md

MODIFIED
(root)           DELIVERY_REPORT.md, PRIVACY.md, README.md, RECOVERY_GUIDE.md, SECURITY.md,
                 THREAT_MODEL.md, settings.gradle.kts
app/             build.gradle.kts, src/main/AndroidManifest.xml
app/src/androidTest/java/app/ptgallery/
                 AppLaunchTest.kt, PlatformSecurityDeviceTest.kt, UiFlowTest.kt
app/src/debug/java/app/ptgallery/data/telegram/      FakeTelegramGateway.kt
app/src/main/java/app/ptgallery/
  (root)         AppCoordinator.kt
  backup/        BackupEngine.kt, BackupMaintenance.kt, BackupRepository.kt, CatalogSync.kt,
                 Mappers.kt
  backup/work/   BackupScheduler.kt, Notifications.kt, Workers.kt
  data/db/       Daos.kt, Entities.kt, PtgDatabase.kt
  data/media/    MediaScanner.kt, MediaStoreSource.kt
  data/settings/ SettingsRepository.kt
  data/telegram/ TdlibGateway.kt
  di/            AppModule.kt
  faces/         FaceIndexer.kt, FrameDecoder.kt
  restore/       MediaStoreExporter.kt, RemoteCatalogService.kt, RestoreEngine.kt
  ui/            RootViewModel.kt
  ui/backup/     BackupScreens.kt, BackupViewModel.kt
  ui/common/     Components.kt, ErrorText.kt, Formats.kt
  ui/gallery/    AlbumsScreen.kt, GalleryViewModel.kt, MediaGrid.kt, SearchScreen.kt,
                 TimelineScreen.kt
  ui/nav/        AppNavHost.kt
  ui/people/     PeopleScreens.kt, PeopleViewModel.kt
  ui/restore/    RestoreScreens.kt, RestoreViewModel.kt
  ui/settings/   DiagnosticsAndAbout.kt, SettingsScreens.kt, SettingsViewModel.kt
  ui/viewer/     MediaSurfaces.kt, ViewerScreen.kt
app/src/main/res/
                 layout/view_player.xml, values/strings.xml, values/themes.xml,
                 values-night/themes.xml
app/src/sharedTest/java/app/ptgallery/testing/       Fakes.kt, Harness.kt, UiFakes.kt
app/src/testDebug/java/app/ptgallery/
                 BackupPipelineTest.kt, FacePipelineTest.kt, PlatformPolicyTest.kt,
                 RestoreFlowTest.kt
core-common/src/main/kotlin/app/ptgallery/common/
                 backup/BackupStateMachine.kt, model/Models.kt
core-crypto/src/main/kotlin/app/ptgallery/crypto/    Catalog.kt, ContainerFormat.kt

DELETED
core-common/src/main/kotlin/app/ptgallery/common/faces/VideoSampling.kt
```

## 3. Database schema and migrations

Version 2 → 3, with the 1 → 2 step kept (1 → 3 is tested). Migrations are explicit only; a
test fails if destructive migration appears anywhere in the sources. Exported schema:
`app/schemas/app.ptgallery.data.db.PtgDatabase/3.json`.

| Table | Change |
|---|---|
| `local_media` | `availability` values renamed (`REMOVED` → `DELETED`, `INACCESSIBLE` → `PERMISSION_LOST`); new `sizeSkipLifted` (skipped for size, fits again, not queued yet) |
| `backup_objects` | New `remoteAvailability` (`AVAILABLE`, `MISSING`, `CORRUPTED`, `UNKNOWN`) and `remoteCheckedAtMs`; the old "missing in Telegram" state becomes complete + `MISSING`. **No foreign keys**, so nothing on the phone can cascade into a backup |
| `restore_jobs` | New `exportPolicy`, `removeLocation` ("Restore to device") |
| `backup_albums` (new) | Stable album id, name, folder, and the local folder feeding it, if any |
| `backup_album_media` (new) | Many-to-many membership; cascades only from its album or its backup |
| `remote_tasks`, `remote_inventory` (new) | Resumable load and scan checkpoints, and the current listing |
| `recovery_items` (new) | Recovery results and the action taken on each |
| `preview_jobs` (new) | Preview state and retries |
| `face_recluster_pending` (new) | Face groups to recalculate after removing faces |

The migration also rebuilds albums from each backup's own metadata (with the same ids a load
derives), deletes face data that didn't come from a still photo (video frames, and GIFs, which
are then re-analysed), queues the affected groups for recalculation, and drops restored person
names attached to non-photos. It deletes **no** backup record, Telegram reference or photo
face group.

The states are kept apart: **local** in `local_media.availability`; **remote** in
`backup_objects.remoteAvailability`; **backup state** as backed up (object complete and
usable remotely), uploading (object pending; item encrypting, uploading or verifying),
failed (item `FAILED_*`) and deleted remotely (object complete + `MISSING`; linked items
`REMOTE_DELETED`).

**Remote format:** captions, file names and catalog schema 1 are unchanged. Only optional
fields were added: the album id in encrypted item metadata, a thumbnail in the encrypted
header of each item's first part, and albums in the catalog. 1.0.0 can still read new
indexes.

## 4. Maximum backup file size

* **Setting:** Settings → Network, battery and storage → *Backup file-size limit* (the
  Backup tab's *Network and storage* row opens the same screen): a switch, a number,
  MB or GB (binary: 1 MB = 1,048,576 bytes; 1 GB = 1,073,741,824), presets of 25 MB, 100 MB,
  500 MB, 1 GB, 2 GB and *No limit* (the default), the current value, and validation. Stored
  in DataStore as a `Long` byte count. Parsed with `BigDecimal`, rounding down; empty,
  non-numeric, `NaN`, exponent, zero, negative and over-1-TiB input can't be saved.
* **Rule:** backed up only if `sizeBytes <= limit`, for photos and videos, whatever the
  network, charging state, folder selection or manual backup.
* **Unknown size:** probed through the file itself (`AssetFileDescriptor`); if still unknown
  it's never uploaded, with or without a limit, and appears under *Needs attention*.
* **Enforced:** when queueing; when the limit changes (waiting and paused uploads that no
  longer fit are skipped, one already uploading finishes); and again **just before
  encryption**, with the size actually read while hashing.
* **Shown** as *Skipped: exceeds backup size limit*, never as a failure. The backup queue's
  *Skipped: size limit* list shows name, size and limit.
* **Re-evaluation:** after raising the limit with automatic backup on, files that now fit are
  queued (only from the selected folders). Otherwise they're shown as fitting again until
  *Re-evaluate skipped files* queues them, each once.

## 5. Previews after the original is deleted

* Deleting a local file only changes its local availability. Backup records, albums and
  Telegram references stay, and tiles say *Backed up · Deleted from device*.
* The preview comes from, in order: the app-private thumbnail cache; the encrypted thumbnail
  in the first part's header, which needs only the first bytes of that part (authenticated,
  within the first 64 KiB); for 1.0.0 backups without one, a whole-file download that happens
  by itself only for photos up to 5 MB on screen (the decrypted copy is deleted at once), and
  otherwise when the user taps *Load preview*.
* A damaged cached file is deleted and fetched once more; if that fails too, the tile offers
  *Retry*. Every state is shown as text, never a blank tile: *Downloading encrypted preview*,
  *Decrypting preview*, *Remote file unavailable*, *Wrong recovery key*, *Corrupted backup*,
  *Retry required*.
* A backup whose message no longer exists is marked missing and never shown as available.
* Thumbnails are at most 30 KB, padded to a fixed length before encryption so their size
  reveals nothing, and cached only in app-private cache storage (at most 200 MB).

## 6. Load from Telegram

A unique foreground WorkManager job (`ptg-sync`) with a notification and *Cancel*, which
continues with the screen off. Checkpointed phases: **connect** (signed in, network policy);
**list** every app file, saving the cursor after each page; **catalog**: for every backup set,
the newest valid index, falling back to older ones if damaged, with a wrong or missing key
reported (device-bound sets are explained as such), imported in one transaction; **verify**
every part against Telegram, looking a message up directly before calling it missing;
**previews**: encrypted thumbnails for the newest 60 items not on the phone. Full photos and
videos are downloaded only when opened or restored.

Imports are idempotent (no duplicates), never delete entries just because an index doesn't
list them (deletion records are respected), link identical local files and rebuild albums.
After process death a run resumes from its checkpoint; a typed passphrase is held only in
memory, so it's asked for again. Network settings apply; a metered connection is confirmed
first, and *Use this connection once* allows one run. Telegram's flood waits are honoured, and
transient errors retry with exponential back-off, at most 10 attempts.

## 7. Recovery scan

Phases: connect, scan the phone, list, read indexes, **discover** (rebuild unknown backups
from their encrypted headers), **verify** every backup against Telegram and the phone (hashing
only same-sized files), then list files with no backup. A result is recorded only for
something actually checked, and "deleted from device" is claimed only with full access.

| Group | Meaning | Offered |
|---|---|---|
| Protected | On both sides, or backed up while the phone copy can't be checked | Nothing |
| Deleted from device | Backup intact, phone copy gone | Restore |
| Missing from Telegram | Phone copy present, backup missing or damaged | Back up again (size limit, network, duplicate and encryption rules apply) |
| Discovered in Telegram | Added to the index by this scan | Restore (nothing if the phone already has it) |
| Not backed up | Phone file with no backup | Back up now, if the rules allow |
| Unrecoverable | Neither side has it | Remove entry, after confirmation |

Filters show counts and each has *Select all*; selection actions apply only to items they can
succeed on, and an action already taken isn't offered again.

**Cancellation:** both the button and the notification record the request first, then stop
the work. A watcher cancels even a download in progress, and the run checks between pages,
between records, before downloads and before database writes. Partial downloads are
deleted, finished results are kept, unchecked items are never called missing, and nothing in
Telegram changes. The card then says *Recovery scan cancelled.*, with how many items were
checked and need attention, and offers *Resume scan* (from the checkpoint) or *Start new
scan*. There's only ever one scan.

**Screen off:** the scan runs as foreground work, and holds a *network lease* that keeps
Telegram connected in the background on any connection the settings allow (or the one allowed
for that run). With no lease, the app still goes offline in the background.

## 8. Restore: tap versus selection

One rule for the timeline, albums, people, search and recovery results. A **tap** opens: the
item is downloaded, verified and decrypted into private cache, with progress, *Cancel*,
*Retry*, and a question before using a connection the settings rule out; a missing or damaged
backup says so instead. A **long press** starts selecting; only then do checkboxes appear,
and taps or checkboxes toggle. Back leaves selection first. Screen readers get *Open* and a
separate *Select* action. A second tap can't open a second viewer.

## 9. Album filtering

Albums are now stored with permanent random ids that don't depend on the phone's folder ids
(for 1.0.0 backups, derived from folder and album name). Membership is a join table, saved in
the encrypted index and rebuilt on import. The album screen takes only the id from its
navigation arguments and queries by join. An invalid or unknown id shows *Album not found*
and goes back; it can never show the whole library. An empty album shows an empty state.
Membership follows moves and folder renames on the phone, survives deleting files there, and
identical content in two folders belongs to both albums. Selection survives rotation and
process death.

## 10. Video player layout

Media3 still plays the video, but its built-in controller is off. One Compose layout draws
every control **below** the picture, in its own space, padded for navigation bars, gesture
areas and cutouts. Portrait: seek bar, buttons, then a full-width labelled volume row.
Landscape: seek bar, then buttons with the volume beside them; from 840 dp wide, one row. In
landscape, where height is scarce, the viewer's translucent top bar lies over the top of the
picture while it shows. Touch targets are at least 48 dp (sliders are drawn 44 dp tall inside
Compose's 48 dp touch area, checked by touching just outside the drawing), at least 8 dp
apart. The seek bar changes only the position, the volume slider only the volume. Controls
hide after 3.5 s of playback, never while dragging or with TalkBack on; one tap brings them
back, and in portrait the picture doesn't jump. Position, volume, mute and picture rotation
survive screen rotation and leaving the screen. The picture is fitted, never cropped.

## 11. Build and test commands

JDK 21, Android SDK platform 36 and Build-Tools 36.0.0 (see [README](README.md)).

```powershell
$env:JAVA_HOME = "C:\path\to\jdk-21"
.\gradlew.bat :core-common:test :core-crypto:test :app:testDebugUnitTest
.\gradlew.bat :core-common:lint :core-crypto:lint :app:lintDebug
$env:ANDROID_SERIAL = "emulator-5556"          # an emulator in airplane mode
.\gradlew.bat :app:connectedDebugAndroidTest
.\gradlew.bat :app:assembleDebug "-Pptg.fakeTelegram=true"      # offline fake, debug only

$key = "$env:USERPROFILE\.ptgallery-signing"   # the 1.0.0 signing key
$pw = (Get-Content "$key\password.txt" -Raw).Trim()
.\gradlew.bat :app:assembleRelease "-Pptg.release.storeFile=$key\ptgallery-release.p12" `
  "-Pptg.release.storePassword=$pw" "-Pptg.release.keyAlias=ptgallery" "-Pptg.release.keyPassword=$pw"
```

## 12. Build result

**Success.** The debug, on-device test and release builds all succeed on the final code.
`CloudGallery-1.1.0.apk`: 113,658,108 bytes; arm64-v8a, armeabi-v7a and x86_64; package
`app.ptgallery`, version 1.1.0 (code 2); signed (APK signature scheme v2) with the 1.0.0 key,
certificate SHA-256
`66:72:ED:F4:0D:6D:6A:1F:4B:84:30:55:6C:A8:D1:92:C8:93:0A:05:52:DA:46:8D:C1:C2:EA:B9:4B:BB:5A:AF`;
permissions unchanged from 1.0.0; passes the 16 KB page-alignment checks (`zipalign -P 16`, and
the load segments of all 64-bit native libraries). The fake gateway and its strings are absent (only the
fake-mode banner's text is compiled in), no Telegram API ID or hash is built in, and the
signing password isn't in the APK.

APK SHA-256: `27398f87eb88b3ddfbf4184f301a9621e915a47f2453b66ea6929c9cfc246bfa`

## 13. Test result

**JVM: 254 passed, 0 failed, 0 skipped** (core-common 60, core-crypto 45, app 149). New or
extended in 1.1.0: `CloudGalleryRulesTest`, `CatalogExtensionsTest`, `SizeLimitTest` (12),
`CloudSyncTest` (11), `RecoveryScanTest` (10), `RestoreViewModelTest` (5), `MigrationTest`
(3, on databases built from the exported version 1 and 2 schemas), `BackgroundNetworkTest`
(2, screen off with the real app coordinator), `FacePipelineTest` (9), and Compose screen
tests on Robolectric: `BackupBrowsingUiTest` (11), `SettingsEverywhereTest` (7) and
`VideoPlayerLayoutTest` (8).

**On device: 21 of 21 passed** on an Android 16 (API 36) emulator in airplane mode, with the
real TDLib build: `AppLaunchTest` (1: the real app, with Settings from every tab and Back),
`UiFlowTest` (9), `PlatformSecurityDeviceTest` (4: Keystore, SQLCipher, migration 1 → 3) and
`NativeAndMediaDeviceTest` (7).

On Android 15 (Google's experimental 16 KB-page image) the first full run passed 20 of 21:
the restore UI test closed its database while the restore was still writing. After fixing the
test's clean-up, the 9 UI tests passed there. That image then crashed natively three times
(its system UI; the app process once, inside just-in-time compiled Compose code; and Android's
own system process, which ended a full run early), so the final full run used Android 16.

**Emulator checks with the fake Telegram** (Android 15, debug build):

1. **Upgrade:** 1.0.0 with 22 photos and 2 videos backed up, then 1.1.0 installed over it. No
   crash; counts and last-backup time kept; albums rebuilt (Camera 17, Trips 7); Trips showed
   only its 7.
2. **Deleted original:** a photo deleted from the phone stayed in its album as *Backed up ·
   Deleted from device*, with a preview from the encrypted backup. It opened, and *Restore to
   device* put it back in `Pictures/Trips` at its exact size.
3. **Recovery scan with the screen off**, manual backup mode: started with no network, screen
   turned off, then the network restored while asleep. The scan ran and finished with the
   screen off, and reported the deleted photo correctly. Android doesn't let work that starts
   in the background become a foreground service, and the app carried on without one. The
   usual case, where the screen turns off after the service has started, is covered by the
   JVM test with the real app coordinator.
4. **Cancel and resume:** a waiting scan was cancelled (*Recovery scan cancelled.*), nothing
   ran when the network returned, and *Resume* asked before using mobile data, then finished.
5. **Video player:** no overlaps in portrait or landscape.

The button, landscape and waiting-state fixes in section 1 were rechecked on the emulator;
the restored state, the media-access note and the singular wording are checked by JVM tests.

**Release APK** (Android 16, airplane mode): the published 1.0.0 was installed and set up,
then 1.1.0 installed over it. It opened straight to the gallery; the tabs, Settings,
Diagnostics (TDLib 1.8.70 loads after R8), About and the signed-out Restore screen worked,
with no crashes.

## 14. Lint result

`:core-common:lint :core-crypto:lint :app:lintDebug` on the final app code: **no issues** in
any module. One error found during the work (an unused `Scaffold` padding in the viewer) was
fixed. The release build also passed lint's release check. The deliberate exceptions
(`OldTargetApi` and "newer version available" notices) are unchanged and explained in
`app/build.gradle.kts`.

## 15. Remaining limitations

* **Real Telegram has never been tested**: it's blocked on the development network, and no
  real-TDLib build was run with a network. Sign-in, upload, download, deletion, header-only
  downloads, download cancellation, flood waits and private-chat checks are verified only
  against the fake.
* The release APK was smoke-tested without signing in, so signed-in features in the R8 build
  are unverified.
* Screen-off behaviour on physical phones with manufacturer battery restrictions is
  unverified. Android 15+ limits `dataSync` foreground services to about 6 hours in 24; a load
  or scan stopped by that resumes later from its checkpoint.
* 1.0.0 backups have no embedded thumbnail: small photos preview by downloading the whole
  file, and videos and photos over 5 MB need *Load preview*.
* The optional "keep full copies offline" setting isn't implemented; nothing downloads full
  media automatically.
* An index rebuilt from files alone puts each item only in the album recorded at upload.
* Leaving animated GIF and WebP out of face grouping relies on Android's decoder and has no
  automated test.
* 1.0.0's sweep of window sizes (small phone, large text, foldable, tablet) wasn't repeated for
  the new screens: they were checked on one 360×800 dp emulator phone, and only the video
  player was tested at several sizes.
* Not tested: physical devices, TalkBack, real biometrics, face-grouping accuracy, very large
  libraries, or killing the app process on a device. English only. No security audit.
* On very short screens (568×320 dp) the open keyboard hides the sign-in and passphrase
  fields, as in 1.0.0.

**Manual setup still required (app owner):** back up `%USERPROFILE%\.ptgallery-signing\` (keystore and
password; without both, installed copies can't be updated). Enter your own Telegram API ID
and hash in the app ([TELEGRAM_SETUP](TELEGRAM_SETUP.md)). Before testing with real
Telegram, check that your network and device rules allow it. Before sharing the app, get a
legal review of the face model or replace it ([THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES.md)).

## 16. Acceptance checklist

All checks use the fake Telegram unless stated. JVM = JVM test, by class and (shortened) test
name; Device = on-device test; Emulator = the numbered checks in section 13.

| # | Criterion | Implementation | Verification |
|---|---|---|---|
| 1 | Face grouping processes still images only | The query selects still types; the indexer rechecks kind, type and video address; the decoder rechecks the provider's type and rejects animations | JVM: `FacePipelineTest` "every still image format is analysed and no video ever is", "a video address is never decoded"; rules "jpeg png webp heic and heif". Animation rejection: review |
| 2 | Videos never appear in face groups | As 1; People shows photos only | JVM: as 1, and rules "mp4 mkv avi mov webm and every other video type are rejected" |
| 3 | Existing video-face records removed safely | Migration, plus an idempotent clean-up at start and before indexing; groups recalculated, named and corrected ones keep their photos | JVM: `MigrationTest` (1.0.0 schema); `FacePipelineTest` "faces taken from videos ... are removed and photo groups stay" |
| 4 | Settings reachable from every top-level page | Shared top bar's Settings action; viewers' menus; one Settings screen, Back returns to the origin | JVM: `SettingsEverywhereTest` (12 screens with exactly one 48 dp button, restore viewer menu, Back keeps scroll, never stacked, keyboard). Device: `AppLaunchTest` (every tab and Back). On-device viewer's menu: review |
| 5 | Configurable limit in MB or GB | `SizeLimitSection`, `BackupSizeLimit`, DataStore | JVM: `SettingsEverywhereTest` "only a valid size limit can be saved"; rules "binary units", "invalid input can never become a limit" |
| 6 | Only files at or below the limit are backed up | Queue time, limit change, and the real size just before encryption | JVM: `SizeLimitTest` "one byte under and exactly at the limit ...", "the real size is checked again ...", "... size can't be determined is never uploaded", "... over mobile data and in manual mode" |
| 7 | Oversized shown as skipped, not failed | Own skipped status and queue list | JVM: `SizeLimitTest` "one byte under ..." (no failure); `SettingsEverywhereTest` "the queue lists files skipped for their size ..." |
| 8 | Raising the limit allows re-evaluation | Automatic re-queue, or *Re-evaluate skipped files* | JVM: `SizeLimitTest` "raising the limit queues ... once each", "... the re-evaluate button queues ...", "re-evaluating measures files again ..." |
| 9 | Local deletion neither deletes nor blanks a backup | No cascade; deletion changes only local state; preview chain | JVM: `CloudSyncTest` "deleting the original keeps its backup, album and a preview". Emulator 2 |
| 10 | Remote-only photos preview, open and restore | Preview loader, restore viewer, *Restore to device* | JVM: `CloudSyncTest` "older backups preview small photos ..."; `RestoreViewModelTest` "opening downloads and verifies ...". Device: `UiFlowTest` restore. Emulator 2 |
| 11 | Load from Telegram syncs the whole catalog and albums | Sync engine | JVM: `CloudSyncTest` "loading from telegram brings every backup and album", "... interrupted when the process dies ...", "... missing from an older index ... are kept"; `RestoreFlowTest` new-device restore |
| 12 | No duplicates | Idempotent import | JVM: `CloudSyncTest` "loading again adds no duplicates" |
| 13 | Scan tells local from remote deletion | Verified remote state compared with the phone | JVM: `RecoveryScanTest` "every item lands in the right category", "with only some photos shared ..."; rules "deletion is only claimed when it can be seen". Emulator 3 |
| 14 | Remote present, local deleted: Restore | Classifier actions | JVM: `RecoveryScanTest` "restore, back up again and remove act only on ...". Emulator 3 |
| 15 | Local present, remote deleted: Back up again | Classifier actions, all policies | JVM: `RecoveryScanTest` as 14 (new version), "backing up again isn't offered when the size limit rules the file out" |
| 16 | Scan cancels and resumes safely | Cancel watcher, checkpoints, no false deletions | JVM: five `RecoveryScanTest` "cancelling ..." tests and "a scan that is waiting can be cancelled and resumed"; `CloudSyncTest` "... can't remove the index being read". Emulator 4 |
| 17 | A tap opens a Restore item | One selection rule | JVM: `BackupBrowsingUiTest` "a tap opens ...", "the restore timeline and its search ...", "recovery results open ..." |
| 18 | Long press or checkbox selects | Same | JVM: as 17, and "screen readers get open and select as separate actions" |
| 19 | An album shows only its media | Join on the stable album id | JVM: `RestoreViewModelTest` "a backup album shows exactly its own items, here and after loading elsewhere". Emulator 1 |
| 20 | Empty or invalid albums never show everything | Id check, *Album not found* | JVM: `RestoreViewModelTest` "an empty album is empty and an unknown album never shows everything"; `BackupBrowsingUiTest` "a missing album says so" |
| 21 | Volume control overlaps nothing | One layout below the picture | JVM: `VideoPlayerLayoutTest` (five screen sizes with gesture, three-button and cutout insets; sizes, spacing, touch). Emulator 5 |
| 22 | Migrations preserve data | Explicit migrations | JVM: `MigrationTest` (versions 1 and 2 → 3). Device: `PlatformSecurityDeviceTest` 1 → 3. Emulator 1 (real encrypted database) |
| 23 | Background work survives process death | Checkpointed runs, saved queue and parts, unique work | JVM: `CloudSyncTest` "... when the process dies continues from its saved page", `RecoveryScanTest` resume tests, `BackupPipelineTest` resume with a new engine. **Simulated**; no real process kill on a device |
| 24 | Builds successfully | | Section 12 |
| 25 | Unit, migration and UI tests pass | | Section 13 |
| 26 | Lint reports no unresolved errors | | Section 14 |
