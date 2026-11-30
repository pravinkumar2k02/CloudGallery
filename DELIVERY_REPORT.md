# Delivery report: version 1.0.0

Recorded 2026-12-01. For developers and reviewers.

**Status:** the app builds and its logic is covered by automated tests against a **fake**
Telegram. **It has never signed in to, uploaded to or downloaded from real Telegram**, because
Telegram is blocked on the development network. The signed release APK has **never been
launched**. Treat this as a pre-release: test with unimportant files and keep other copies.

## 1. Architecture

| Module | Contents |
|---|---|
| `core-common` (pure Kotlin) | Domain models, typed errors, backup state machine, network and battery policy, retry rules, `TelegramGateway` interface, face maths and clustering, search, lock policy, log redaction |
| `core-crypto` (pure Kotlin) | `.ptg` encrypted container, key hierarchy, Argon2id, recovery key, encrypted catalog |
| `app` (Android) | Compose Material 3 UI (MVVM, Hilt), Room on SQLCipher, DataStore, Keystore vault, MediaStore, TDLib user client, WorkManager backup and restore, on-device faces, biometric app lock |

* **Telegram:** a user account through TDLib, not a bot. The destination is Saved Messages or
  a private chat that only you belong to.
* **Encryption:** AES-256-GCM in 1 MiB authenticated chunks, a fresh data key per part,
  random nonces. Passphrase (Argon2id) and recovery key slots let a new device restore.
* **Backup:** resumable, in parts. A part counts only after Telegram confirms it. An
  encrypted, versioned catalog lets another device rebuild the index.
* **Network rules:** checked before and during every transfer, and fail closed.
* **Faces:** ML Kit finds faces and a bundled MobileFaceNet model compares them, all on the
  device.

More detail: [README](README.md), [SECURITY](SECURITY.md), [THREAT_MODEL](THREAT_MODEL.md).

## 2. Files

The project is new, so every file was created.

159 files:

```text
(project root)
    .gitattributes, .gitignore, DELIVERY_REPORT.md, PRIVACY.md, README.md, RECOVERY_GUIDE.md
    SECURITY.md, TELEGRAM_SETUP.md, THIRD_PARTY_NOTICES.md, THREAT_MODEL.md, build.gradle.kts
    gradle.properties, gradlew, gradlew.bat, local.properties.example, settings.gradle.kts
app/
    build.gradle.kts, proguard-rules.pro
app/schemas/app.ptgallery.data.db.PtgDatabase/
    1.json, 2.json
app/src/androidTest/java/app/ptgallery/
    AppLaunchTest.kt, NativeAndMediaDeviceTest.kt, PlatformSecurityDeviceTest.kt, UiFlowTest.kt
app/src/debug/java/app/ptgallery/data/telegram/
    FakeTelegramGateway.kt
app/src/debug/java/app/ptgallery/di/
    TelegramVariant.kt
app/src/main/
    AndroidManifest.xml
app/src/main/assets/
    licenses.txt, mobilefacenet.tflite
app/src/main/java/app/ptgallery/
    AppCoordinator.kt, MainActivity.kt, PtgApplication.kt
app/src/main/java/app/ptgallery/backup/
    BackupEngine.kt, BackupMaintenance.kt, BackupRepository.kt, CatalogSync.kt, Mappers.kt
    UploadSupervisor.kt
app/src/main/java/app/ptgallery/backup/work/
    BackupScheduler.kt, Notifications.kt, Workers.kt
app/src/main/java/app/ptgallery/core/
    SafeLog.kt
app/src/main/java/app/ptgallery/data/db/
    Daos.kt, DatabaseFactory.kt, Entities.kt, PtgDatabase.kt
app/src/main/java/app/ptgallery/data/media/
    DeviceDeleter.kt, MediaScanner.kt, MediaSource.kt, MediaStoreSource.kt
app/src/main/java/app/ptgallery/data/network/
    DeviceStatus.kt
app/src/main/java/app/ptgallery/data/security/
    DeviceCipher.kt, SecretStore.kt, VaultRepository.kt
app/src/main/java/app/ptgallery/data/settings/
    SettingsRepository.kt
app/src/main/java/app/ptgallery/data/telegram/
    ApiCredentialsRepository.kt, TdlibGateway.kt
app/src/main/java/app/ptgallery/di/
    AppModule.kt
app/src/main/java/app/ptgallery/faces/
    FaceEngines.kt, FaceIndexer.kt, FrameDecoder.kt, PeopleRepository.kt
app/src/main/java/app/ptgallery/lock/
    AppLockManager.kt, BiometricAuthenticator.kt
app/src/main/java/app/ptgallery/restore/
    AndroidLocationStripper.kt, ExportPorts.kt, MediaStoreExporter.kt, RemoteCatalogService.kt
    RestoreEngine.kt
app/src/main/java/app/ptgallery/ui/
    PtgApp.kt, RootViewModel.kt
app/src/main/java/app/ptgallery/ui/auth/
    ApiSetupScreen.kt, AuthViewModel.kt, LoginScreen.kt, PhoneNumbers.kt
app/src/main/java/app/ptgallery/ui/backup/
    BackupScreens.kt, BackupViewModel.kt
app/src/main/java/app/ptgallery/ui/common/
    Components.kt, ErrorText.kt, Formats.kt
app/src/main/java/app/ptgallery/ui/encryption/
    EncryptionScreen.kt, EncryptionViewModel.kt
app/src/main/java/app/ptgallery/ui/gallery/
    AlbumsScreen.kt, GalleryActions.kt, GalleryViewModel.kt, MediaGrid.kt, SearchScreen.kt
    TimelineScreen.kt
app/src/main/java/app/ptgallery/ui/lock/
    LockScreens.kt
app/src/main/java/app/ptgallery/ui/nav/
    AppNavHost.kt
app/src/main/java/app/ptgallery/ui/onboarding/
    OnboardingScreen.kt
app/src/main/java/app/ptgallery/ui/people/
    PeopleScreens.kt, PeopleViewModel.kt
app/src/main/java/app/ptgallery/ui/restore/
    RestoreScreens.kt, RestoreViewModel.kt
app/src/main/java/app/ptgallery/ui/settings/
    DiagnosticsAndAbout.kt, SettingsScreens.kt, SettingsViewModel.kt
app/src/main/java/app/ptgallery/ui/theme/
    Theme.kt
app/src/main/java/app/ptgallery/ui/viewer/
    MediaSurfaces.kt, ViewerScreen.kt, ViewerViewModel.kt
app/src/main/res/drawable/
    ic_launcher_foreground.xml, ic_stat_backup.xml
app/src/main/res/layout/
    view_player.xml
app/src/main/res/mipmap-anydpi/
    ic_launcher.xml
app/src/main/res/values/
    strings.xml, themes.xml
app/src/main/res/values-night/
    themes.xml
app/src/main/res/xml/
    data_extraction_rules.xml
app/src/release/java/app/ptgallery/di/
    TelegramVariant.kt
app/src/sharedTest/java/app/ptgallery/testing/
    Fakes.kt, Harness.kt, UiFakes.kt
app/src/testDebug/java/app/ptgallery/
    BackupPipelineTest.kt, EncryptionSetupTest.kt, FacePipelineTest.kt, PlatformPolicyTest.kt
    RestoreFlowTest.kt
core-common/
    build.gradle.kts
core-common/src/main/kotlin/app/ptgallery/common/backup/
    BackupStateMachine.kt, DeviceConditions.kt, DuplicateDetector.kt, NetworkPolicy.kt
    PartPlanner.kt, RetryPolicy.kt
core-common/src/main/kotlin/app/ptgallery/common/error/
    AppError.kt
core-common/src/main/kotlin/app/ptgallery/common/faces/
    FaceClusterer.kt, FaceMath.kt, PeopleEditor.kt, VideoSampling.kt
core-common/src/main/kotlin/app/ptgallery/common/gallery/
    SearchFilter.kt, Timeline.kt
core-common/src/main/kotlin/app/ptgallery/common/io/
    Hashing.kt
core-common/src/main/kotlin/app/ptgallery/common/model/
    Models.kt
core-common/src/main/kotlin/app/ptgallery/common/security/
    LockPolicy.kt, LogRedactor.kt, PassphraseStrength.kt
core-common/src/main/kotlin/app/ptgallery/common/telegram/
    RemoteNaming.kt, TelegramErrorParser.kt, TelegramGateway.kt
core-common/src/test/kotlin/app/ptgallery/common/
    BackupLogicTest.kt, DisplayedAuthStateTest.kt, FaceGalleryPrivacyTest.kt
core-crypto/
    build.gradle.kts
core-crypto/src/main/kotlin/app/ptgallery/crypto/
    Catalog.kt, ContainerFormat.kt, ContainerReader.kt, ContainerWriter.kt, Kdf.kt, Primitives.kt
    RecoveryKey.kt, Vault.kt
core-crypto/src/test/kotlin/app/ptgallery/crypto/
    ContainerTest.kt, KeyAndCatalogTest.kt, TestSupport.kt
gradle/
    libs.versions.toml
gradle/wrapper/
    gradle-wrapper.jar, gradle-wrapper.properties
```

## 3. Build and run

Needs JDK 21 and Android SDK platform 36 with Build-Tools 36.0.0. Set `sdk.dir` in
`local.properties` (see `local.properties.example`).

```powershell
$env:JAVA_HOME = "C:\path\to\jdk-21"

.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:installDebug
.\gradlew.bat :app:assembleDebug "-Pptg.fakeTelegram=true"     # offline fake, debug only

.\gradlew.bat :core-common:test :core-crypto:test :app:testDebugUnitTest
.\gradlew.bat :core-common:lint :core-crypto:lint :app:lintDebug
.\gradlew.bat :app:connectedDebugAndroidTest                   # device or emulator
```

Signed release, using the key created for version 1.0.0:

```powershell
$key = "$env:USERPROFILE\.ptgallery-signing"
$pw = (Get-Content "$key\password.txt" -Raw).Trim()
.\gradlew.bat :app:assembleRelease "-Pptg.release.storeFile=$key\ptgallery-release.p12" `
  "-Pptg.release.storePassword=$pw" "-Pptg.release.keyAlias=ptgallery" "-Pptg.release.keyPassword=$pw"
```

## 4. Manual setup still required

1. **Back up the signing key.** `%USERPROFILE%\.ptgallery-signing\` holds the keystore and
   its password, only on the build machine. Without both, no later version can update an
   installed copy. Move the password into a password manager. Neither file is in the repo.
2. **Telegram API ID and hash** from `my.telegram.org`, typed into the app
   ([TELEGRAM_SETUP](TELEGRAM_SETUP.md)). None are in the repo or the APK.
3. Check that using Telegram is allowed on any network or device your organisation manages.
4. Before sharing the app with others: get a legal review of the face model or replace it
   ([THIRD_PARTY_NOTICES](THIRD_PARTY_NOTICES.md)), and check Telegram's API Terms,
   including their rules about app names.

## 5. Test, lint and build results

| Check | Result | Which code it covers |
|---|---|---|
| JVM tests | **165 pass, 0 fail**: core-common 48, core-crypto 38, app 79 | Run before the last two layout-only changes |
| Lint | 0 issues in three modules | **An earlier build; not re-run.** The final release build passed lint's fatal-issue check |
| Device tests (Android 17 emulator, offline) | 21 pass | **An earlier build; not re-run.** The test sources compile against the final code |
| Release build | **Success**, signed (APK signature scheme v2), 113,476,156 bytes | Final code |

Static checks on the release APK: package `app.ptgallery` 1.0.0, minSdk 26, targetSdk 36;
arm64-v8a, armeabi-v7a and x86_64; all 12 64-bit native libraries aligned to 16 KB; no
required hardware feature that would exclude a phone; no fake-Telegram code; empty built-in
API credentials.

SHA-256 of the released APK:
`b95d47db412eeaa4f540ce21a2fcdfa111e2d392a8b63406860a5b55e291a548`

### Android 15 and screen sizes

Run with the fake Telegram on an Android 15 (API 35) emulator with **16 KB memory pages**.
The runs used successive builds as faults were fixed.

| Layout | Result |
|---|---|
| 360×800 dp phone, all screens | Pass after fixes |
| 320×568 dp small phone | Pass after fixes |
| 360×800 dp at 200% text | Pass after fixes |
| 673×841 dp unfolded foldable | Pass |
| 1280×800 dp tablet, landscape, dark | Pass |
| 800×360 dp landscape with camera cutout | Pass with the previous side rail; not repeated with the final compact rail |
| 568×320 dp small phone, landscape | All five tabs visible with the final compact rail. **Open keyboard hides sign-in and passphrase fields** |

**Android 16 was not run.** Android 15 had no run of the device-test suite.

### Faults found and fixed during this pass

1. **Restore over mobile data always failed** when "Wi-Fi or mobile data" was selected, with
   no prompt to allow it. Restores now follow every network setting, with a one-time
   override.
2. A new installation showed Telegram API credentials as configured and "Connecting".
3. Android 15: the keyboard covered the repeat-passphrase and recovery-key fields.
4. The Restore screen's list could not be reached in landscape.
5. The face-grouping consent text could not be scrolled on short screens; the export dialog
   and country list did not fit them.
6. Landscape phones lost most of the screen to the bottom bar, and the fifth tab could be
   cut off. Short windows now use a compact, scrollable side rail.
7. The selection title, tab labels and dashboard rows broke words on narrow screens or with
   large text.
8. Rotating or folding cleared half-typed input.
9. The foreground-service helper also swallowed coroutine cancellation.
10. The Restore error card offered a misleading "Open restore" button.

## 6. Known limitations

* Nothing has been verified against real Telegram, including TDLib's private-chat check,
  flood-wait formats and upload cancellation.
* The release (R8) APK has never been run.
* No physical phone, TalkBack, real biometric prompt, or process-kill or reboot test.
* Face grouping accuracy is unmeasured. No professional security audit.
* The rest are listed in [README](README.md#known-limitations).

## 7. Acceptance checklist

Status: **Auto** = automated tests with fakes at the Telegram and platform edges.
**Not live** = never exercised against real Telegram.

| # | Criterion | Implementation | Evidence (test) | Status |
|---|---|---|---|---|
| 1 | Builds successfully | Gradle, 3 modules | Signed release and device-test sources built from final code | Met |
| 2 | Phone, code and 2FA sign-in | `TdlibGateway`, `AuthViewModel`, `LoginScreen` | `loginWalksThroughPhoneCodeAndTwoStepPassword`; offline TDLib up to the phone prompt (both earlier build) | Auto, **not live** |
| 3 | Media found through supported APIs | `MediaStoreSource`, `MediaScanner`, photo picker | `mediaStoreExportIsDiscoveredReadAndRemoved`; Android 15 listed the test photos and video | Met on emulator |
| 4 | Local, correctable face grouping | `FaceIndexer`, `PeopleRepository`, people screens | *merge moves faces keeps a name and marks them user assigned*; `bundledFaceModelProducesStableUnitEmbeddings` | Auto; accuracy unmeasured |
| 5 | All uploads encrypted first | `BackupEngine`, `core-crypto` | *nothing sent to telegram contains plaintext content or sensitive metadata* | Auto, not live |
| 6 | No plaintext media or sensitive metadata in messages | `RemoteNaming` | *remote names and captions carry only random identifiers*; *ciphertext exposes neither metadata nor content* | Auto, not live |
| 7 | Wi-Fi only blocks mobile uploads | `UploadSupervisor`, `NetworkPolicyEvaluator` | *wifi only never uploads over mobile data and never lets telegram use it*; *an upload is aborted the moment the network stops being wifi and resumes later* | Auto, not live |
| 8 | Wi-Fi or mobile works on either | Same, and restore policy | *wifi or mobile works over either network and counts mobile bytes*; *with wifi or mobile chosen a restore runs over mobile data without asking* | Auto, not live |
| 9 | Interrupted uploads resume or restart safely | Part records, idempotent adoption | *an upload whose confirmation was lost is adopted instead of duplicated*; *process death during upload resumes safely with a new engine* | Auto, not live |
| 10 | Restore and decrypt photo and video | `RemoteCatalogService`, `RestoreEngine` | *a new device restores a photo and a video with only the passphrase* | Auto, not live |
| 11 | Wrong key and modified data rejected | `ContainerReader` | *every single modified byte is rejected*; *wrong key is rejected* | Met (auto) |
| 12 | Large videos not loaded into memory | 1 MiB streaming | *large input is processed without ever buffering more than one chunk* | Auto (64 MiB data) |
| 13 | Background work survives process death | WorkManager, Room, interrupted-work recovery | *process death returns in-flight work to the queue only* | Simulated; no real kill or reboot |
| 14 | Queue, progress, failures and recovery actions visible | Dashboard, queue, history | `queueItemsCanBePausedResumedAndRemoved` (earlier build); screens viewed on Android 15 | Met on emulator, fake |
| 15 | No secrets in the repository | `.gitignore`, in-app or local credentials | *no api credentials are committed*; scan of committed files | Met |
| 16 | Tests pass | See section 5 | 165 JVM pass; device tests not re-run on final code | **Partly** |
| 17 | Lint and security warnings resolved or documented | Documented suppressions in build files | Lint 0 on an earlier build; not re-run on final code | **Partly** |
