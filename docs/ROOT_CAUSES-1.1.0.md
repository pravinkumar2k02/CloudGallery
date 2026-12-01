# Root causes of the 1.0.0 defects

Phase 1 findings, recorded before any code was changed. For developers and reviewers.
Line numbers refer to the 1.0.0 sources (commit `5cab494`).

| # | Defect | How it was confirmed |
|---|---|---|
| 1 | Videos are face-grouped | Code. The existing test *a video links each face once* asserted it |
| 2 | Settings missing on most pages | Code |
| 3 | No maximum backup file size | Feature absent |
| 4 | Deleted originals show blank backups | **Reproduced** on an Android 15 emulator with the fake Telegram |
| 5 | "Load from Telegram" incomplete | Code |
| 6 | Recovery scan doesn't find or classify missing files | Code |
| 6a | Recovery scan stops with the screen off (reported later) | **Reproduced** in a unit test |
| 7 | Recovery scan can't be cancelled | Code |
| 8 | Tapping a Restore item only selects it | **Reproduced** on the emulator |
| 9 | Restore album shows all media | **Not reproduced** with distinct folder names; a defect in album identity found in code |
| 10 | Volume bar overlaps the player controls | **Observed** on the emulator, bounds measured |

## 1. Videos are face-grouped
* `LocalMediaDao.needingFaceIndex` (Daos.kt:56) selects every available item, whatever its kind.
* `FaceIndexer.indexOne` (FaceIndexer.kt:101-111) has a video branch that samples up to 20
  frames (`FrameDecoder.videoFrames`, `VideoSampling`) and stores their embeddings with
  `frameTimeMs >= 0`. The People screen crops video frames for them.
* Nothing checks MIME types, so animated GIFs are analysed too.

## 2. Settings
There is no shared app bar. Only Photos (`TimelineScreen`) and Backup (`DashboardScreen`) add a
Settings button. People has a gear that opens face-grouping options, not Settings.

## 4. Blank backups after local deletion
* Restore thumbnails come only from a local URI (`RestoreViewModel.kt:96-107`), built from
  `observeAvailable()`. A deleted original has none.
* No thumbnail is uploaded or generated for a backup, so there is nothing to show instead.
* The tile draws a generic icon (reproduced: a blank grey tile), and tapping it only selects
  it (see 8), so the backed-up content can't be viewed at all.
* The database itself keeps the backup: `BackupObjectEntity` has no foreign key to local media.

## 5. "Load from Telegram"
`RestoreViewModel.loadBackup` runs in `viewModelScope`, so closing the screen, process death or
a screen-off pause ends it with nothing resumable. It imports one catalog and never fetches
previews, so remote-only items stay blank (see 4). It doesn't check that referenced messages
still exist, has no progress or cancel, ignores the network settings, and never updates entries
it already knows (`RemoteCatalogService.importObject` returns early).

## 6. Recovery scan
It only rebuilds catalog entries missing from the database. It doesn't compare them with local
files or with the messages in Telegram, so it can't tell "deleted from the phone" from "deleted
from Telegram", and it has no categories, results or actions.

### 6a. Stops while the screen is off
1. `AppCoordinator.kt:80-91` takes the Telegram client **offline in the background** unless a
   background *upload* would be allowed. Screen off puts the app in the background
   (`MainActivity.onStop`). Reproduced:

   | Case | Screen on | Screen off |
   |---|---|---|
   | Manual mode, unmetered Wi-Fi | Wi-Fi | **offline** |
   | Wi-Fi only, mobile data | mobile | **offline** |
   | Wi-Fi only, metered Wi-Fi | Wi-Fi | **offline** |
   | Wi-Fi only, unmetered Wi-Fi | Wi-Fi | Wi-Fi |

   The same applies to "Load from Telegram", restore downloads and previews.
2. The scan runs in `viewModelScope` with no foreground service and no wake lock, so with the
   screen off Android can let the CPU sleep, block the app's network (Doze) or freeze the
   process.

## 7. No cancellation
The scan has no cancel control, no stored progress and no unique work, so it can only be left
to finish or die.

## 8. Tap selects instead of opening
`RestoreScreens.kt:254-257`: a tap opens only an item **already downloaded**
(`item.isReady`); otherwise it toggles selection. Reproduced: one tap selected the item.

## 9. Restore albums
Albums are not stored. The Restore screen filters the global list by the **album's display
name** (`RestoreScreens.kt:122`, `RestoreViewModel.kt:106`), kept as UI state rather than a
destination. In the reproduction, folders "Camera" (18 items) and "Trips" (8) filtered
correctly. However, folders with the same name merge into one album, and items with no folder
name all fall into "Other". If every backed-up item came from one folder or had no folder name,
that single album would show everything.

## 10. Video player
Two independent control systems are stacked with **no spacing** (`MediaSurfaces.kt:136-175`):
Media3's `PlayerView` controller inside the video view, and a separate Compose row (mute,
volume, rotate) below it. Measured in landscape: the video view ends at y=576 px and the
volume row starts at y=576, and Media3's compact progress bar is drawn on that edge against the
volume slider. In portrait, Media3's seek bar, times and settings button sit directly on the
row. The two hide independently: a tap hides Media3's controls but not the row. Media3 also
hides its bars by sliding them downwards, and Compose doesn't clip embedded views by default.
