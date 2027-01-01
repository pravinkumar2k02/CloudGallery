# Cloud Gallery for Windows

A portable viewer for the photos and videos the Android app backed up. It opens the same
encrypted `.ptg` files with the same **passphrase or recovery key**, shows them on a PC, saves
decrypted copies of what you select, and can **add pictures and videos from the PC** to the
backup. It never changes or deletes anything that is already in the backup. It is written in Rust
and is one `.exe` with no installer.

> **Status: not audited, and the Telegram connection is untested against a real account.**
> Reading and decrypting `.ptg` files is tested byte for byte against files written by the
> Android app's own code, files this program **writes** are opened and fully decrypted by the
> Android app's own code in a test, and the whole viewer is tested on a demo vault. Signing in to
> Telegram, downloading from it and **uploading to it** could not be tried here (it needs a
> Telegram account and a login code), so treat the first run with Telegram as a trial; for
> uploading, start with one small photo. Opening a **folder** of `.ptg` files, and uploading into
> one, does not depend on Telegram at all.

## Using it

1. Unzip `CloudGallery-Windows-<version>-portable.zip` anywhere, including a USB stick, and run
   `cloudgallery.exe`. Windows 10 or 11, 64-bit. Nothing is installed or added to the registry.
2. Choose where your backup is:
   * **Telegram** – the same account and chat the phone app backs up to (Saved Messages, or your
     private channel or group). You need your own Telegram *api_id* and *api_hash* from
     <https://my.telegram.org/apps>, the same kind the phone app uses; the app explains the
     steps. Then enter your phone number, the code Telegram sends, and your two-step password
     if you have one.
   * **A folder of `.ptg` files** – for example files you exported from Telegram Desktop.
3. Enter the **passphrase** you chose on the phone, or the **recovery key**. A phone in
   *device-bound* mode has no passphrase or recovery key, so its backup cannot be opened on a
   PC; that mode exists so that nothing but that phone can read the backup.
4. Browse. Photos and videos are grouped by month, newest first, with filters for Photos,
   Videos, Favourites, albums and people, a search box, and a toolbar: **⬆ Upload** (a menu),
   **☑ Select**, **⟳ Refresh**, the sort order, the thumbnail size (**−**, a slider and **+**;
   **Ctrl + mouse wheel** over the pictures also zooms, and a double-click on the slider resets it)
   and **⚙ Settings**. The buttons light up under the pointer and have a tooltip; they show words
   when the window is wide and only icons when it is narrow, and the toolbar moves to a second line
   when the window is too narrow for one. Shortcuts: **Ctrl+U** upload, **Ctrl+,** settings,
   **F5** refresh.

**The next start is immediate.** The loading screens are for the first time only, while the
program finds your backup. It then keeps the list of its files, and later starts show the gallery
from that list at once, even without a connection (pictures not looked at before need one). What
changed meanwhile is fetched behind the open gallery: new uploads within seconds, and the phone's
edits and deletions when it has written a new index. The passphrase is asked for at each start
unless you tick *Keep this PC unlocked*. *Settings → Reload the backup* reads everything again,
with the loading screens.

**A password for the program** (from 1.11.0). *Settings → Security → Set a password…* makes the
program ask for a password of its own each time it opens. Nothing saved is read and Telegram is
not contacted before it is entered. Tick *Keep this PC unlocked* as well to be asked for this
password only; without it, the backup's passphrase is asked for after the password. *Lock now*
closes the gallery until the password is entered again. Changing it or turning it off needs the
current one. It is only for this program on this PC and is not your backup's passphrase.
**If you forget it**, *Forgot password?* erases what the program saved on this PC and starts from
the beginning: you sign in to Telegram again and enter the passphrase or recovery key. The backup
is not touched.

| In the viewer | |
|---|---|
| Open | Click a thumbnail |
| Next / previous | → / ←, or the arrow buttons |
| Zoom, pan | Mouse wheel or + / −; drag to pan; double-click switches between fitted and actual size (0 or F refits) |
| Details | **I**: name, dates, size, dimensions, album, how it was backed up |
| Video | Space plays or pauses; the bar below seeks and sets the volume |
| Save a copy | *Save copy…* writes the decrypted original after checking every part and its SHA-256 |
| Close | Esc |

### Saving many at once

Click **☑ Select** (it then shows how many are selected; or click the round tick that appears on a
card when you point at it, or Ctrl-click a card) to select pictures. **Shift-click** selects everything from the last one you
clicked, **Ctrl+A** selects everything shown (after the current filter and search), **Esc** clears.
*Save N files…* asks for a folder and writes each original into it, one after the other, with the
same checks as *Save copy…*: every part and the whole file's SHA-256 are verified, a file that
fails is deleted and listed, and the others still go. A name that already exists is never
overwritten (`IMG_1.jpg` becomes `IMG_1 (2).jpg`), and each copy gets the picture's own date as
its modified time. **Cancel** stops after deleting the file being written.

### Adding pictures and videos from the PC

The **⬆ Upload** menu (*Pictures and videos…* or *A whole folder…*, or Ctrl+U, or dropping files
or folders on the window) lists what you chose, with an
optional **album** name, and asks you to confirm. Each file is then encrypted on the PC with your
backup's key, cut into parts of up to 256 MiB, and sent to the same chat (or put into the same
folder) the backup is read from, using the same file names and `PTG1 M` caption as the phone. Only
the encrypted parts leave the PC; the name, dates, size and a small preview are inside them, as on
the phone.

* JPEG, PNG, GIF, WebP, BMP, HEIC/HEIF, AVIF, TIFF and DNG pictures, and MP4, MOV, M4V, MKV, WebM,
  3GP, AVI, MTS/M2TS, WMV and MPEG videos. The picture's EXIF date (with its time zone when it
  has one) is stored as the date taken, else the file's modified time. A preview is made for
  pictures and videos this program can decode (not for HEIC or RAW, or HEVC without Windows'
  extension); the file is uploaded either way.
* A file whose content is **already in the backup** (same SHA-256) is skipped and listed, so
  choosing the same folder twice adds nothing.
* If anything goes wrong with one file (a part cannot be sent, the file changes while it is read,
  you press **Cancel**, or you close the window) the parts of **that file** that were already sent
  are deleted again, so the chat never keeps half a picture; the other files carry on. If even
  the clean-up fails the report says so. A crash or power loss can still leave a part behind; it
  is harmless (the phone ignores an object whose parts are not all there) and can be deleted from
  the chat by hand.
* The upload writes **parts only, no new index**. This program shows them at once (marked
  **NEW**). **The phone lists them by itself** in versions of the Android app that have the setting
  *Find files added from the PC* (on by default): while the app is open (it starts at a look every 15 seconds)
  and with the app closed if background backup is allowed (it starts at once an hour); both times
  can be changed in that app's settings. It reads the chat messages newer than its last look, opens one part of each file it does not know with its own key, adds the files whose parts
  are all there, and includes them in the next index it publishes. An older app needs *Restore →
  Recovery scan* instead. Writing the phone's index from the PC could race with the phone's own
  and is deliberately not done.
* Uploading needs the backup's key slots (a passphrase or recovery key stored in the backup), so it
  isn't offered for a device-bound backup, which a PC could not open anyway.
**Finding your place.** A handle at the right edge shows where you are in the library. Drag it, or
click the strip, to jump; while you scroll, drag or point at it, a bubble names the month at the
top of the screen (*October 2025*), and pointing at the strip also marks where each year starts.

Pictures newer than the phone's last index are found too: an upload that the latest catalog
doesn't list yet is discovered from the file itself and marked **NEW**.

**New uploads appear by themselves.** While the gallery is open, the program looks for uploads
the phone made meanwhile every 20 seconds (one small request to Telegram when nothing is new)
and adds them without reloading; the **⟳** button looks right now. This is polling, not an
instant push, so allow up to about 20 seconds after the phone finishes an upload. Edits and
deletions made on the phone live in the phone's index; when the phone has written a newer one, the
program reads it and updates the gallery in place.

### What it shows and what it doesn't

* JPEG, PNG, GIF, WebP and BMP are shown. **HEIC/HEIF and RAW photos can't be displayed**; they
  show their thumbnail and *Save copy…* instead.
* Videos play with the codecs Windows has. H.264 works everywhere; **HEVC (H.265)** needs the
  free *HEVC Video Extensions* from the Microsoft Store. If a video can't be played the viewer
  says so and still offers *Save copy…*.
* The pictures on the gallery cards are the small previews the phone stored inside each backed-up
  file. Uploads from older versions of the phone app, or ones the phone could not make a preview
  for, have none; the program then **makes one itself** the first time the card is shown: from
  the photo (it downloads and shrinks it) or from a frame of the video, taken about a second in
  with Windows' own video engine and no sound. Up to three are made at a time and each is kept
  in the encrypted thumbnail cache, so it is made only once. This costs a download per item the
  first time (a whole photo, or the start and end of a video), so a big old backup fills in
  gradually as you scroll. If it can't be done (a HEIC photo, an HEVC video without Windows'
  extension) the card shows a picture symbol and pointing at it says why; *Save copy…* still
  works. A preview that couldn't be *read* (Telegram busy, a dropped connection) shows a circling
  arrow and is tried again a few times by itself; *Settings → Retry missing thumbnails* tries
  every failed card again.
* Face groups appear as *People* if the phone included them in its index (the phone setting
  *Include person names in the encrypted index*).

## Where things are kept

Everything the app writes goes into a `data` folder **next to the exe** (or into
`%LOCALAPPDATA%\CloudGallery` if that folder isn't writable, for example in *Program Files*;
set `CLOUDGALLERY_DATA` to choose another). *Settings → Open data folder* shows it.

| File | Contents |
|---|---|
| `settings.json` | Source, chosen chat, thumbnail size; no secrets |
| `telegram-session.bin` | The Telegram login, protected with Windows DPAPI |
| `telegram-api-hash.bin` | Your *api_hash*, protected with DPAPI |
| `file-list.bin` | Where the backup's files are in Telegram, with the index as the phone encrypted it; protected with DPAPI |
| `cache\<vault id>\` | Thumbnails, encrypted with a key derived from your vault key |
| `remembered-vault-key.bin` | Only if you tick *Keep this PC unlocked*; protected with DPAPI |
| `app-password.json` | Only if you set a password for the program: what is needed to check it, not the password |

The *api_hash*, the Telegram session and the remembered key are protected with DPAPI, which
ties them to your Windows account. That stops other users and a copied data folder, but **not** malware or
someone signed in as you; the same is true of the phone's protections. With a password set for the program,
these files and the file list are also encrypted with a key that only the password opens, so someone at
your unlocked PC can't read them either, not even by deleting `app-password.json` or by using an older
version. It can't stop malware that watches you type it. Without a password, *Settings → Lock now* forgets the key at
once; deleting the `data` folder removes everything. The passphrase and recovery key are
never written anywhere unless you opt in with *Keep this PC unlocked*.

Decrypted pictures and videos are kept in memory only. Videos are streamed through the decrypting
reader into Windows' media engine, so no decrypted video touches the disk either. The only
plaintext files are the copies you save yourself.

## Building

Needs the standard Rust toolchain (MSVC, from <https://rustup.rs>) and nothing else: no C
compiler beyond the one Visual Studio Build Tools provide, and no vcpkg or CMake.

```powershell
cd windows
cargo build --release -p cloudgallery-viewer     # target\release\cloudgallery.exe
cargo test --workspace                           # unit tests and the demo-vault tests
cargo clippy --workspace --all-targets
```

The workspace has three crates:

| Crate | Role |
|---|---|
| `ptg-core` | The `.ptg` format: containers, keys, catalog, streaming reader and part writer. No UI, no network |
| `ptg-telegram` | Reading the backup chat over MTProto (grammers), as a random-access reader, and sending parts to it |
| `viewer` | The egui application, Media Foundation video player, DPAPI storage |

`ptg-core` is checked against the Kotlin implementation with fixture files written by the
Android code (`ptg-core/tests/fixtures`; regenerate with `gradlew :core-crypto:test --tests
"*InteropFixtureTest" -Pptg.fixtures.out=...`), and the Kotlin tests read the same fixtures
back, so a change on either side that breaks compatibility fails a test.

### Trying it without a phone backup

`tools\make-demo-vault.ps1` builds a realistic demo vault (47 items: photos, a screenshot,
videos, an edited and a deleted item, two uploads newer than the catalog) using the Android
code, then you can point the viewer at `windows\target\demo-vault\vault`. The passphrase is
printed in `windows\target\demo-vault\manifest.json` (test data only).

### Debug-only test hooks

Debug builds (not the release exe) read a few environment variables to drive the UI for
screenshots: `CLOUDGALLERY_TEST_PASSPHRASE`, `_FILTER`, `_SEARCH`, `_THUMB`, `_INFO`, `_OPEN`,
`_SAVE_DIR` (save here instead of asking for a folder), `_UPLOAD_FILES` (`;`-separated files to
upload instead of opening the file dialog) and `_SAVED_LIST` (keep the file list for a folder too,
so the instant start can be tried without Telegram). They are compiled out of release builds.

### Files this program writes, checked by the phone's code

`ptg-core/tests/fixtures/rust-written/` holds `.ptg` parts that `ptg-core`'s writer produced
(a small photo, multi-part photos and videos, an empty file, a file exactly one part long, a huge
nominal part size). `RustWrittenFixtureTest` in the Kotlin `core-crypto` module opens and fully
decrypts them with the phone's own reader. Regenerate them (only if the format code changes) with

```powershell
cd windows
cargo test -p ptg-core --test writer_interop -- --ignored
```
