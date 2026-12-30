# Cloud Gallery for Windows

A portable viewer for the photos and videos the Android app backed up. It opens the same
encrypted `.ptg` files with the same **passphrase or recovery key**, shows them on a PC, and
never uploads, changes or deletes anything. It is written in Rust and is one `.exe` with no
installer.

> **Status: not audited, and the Telegram connection is untested against a real account.**
> Reading and decrypting `.ptg` files is tested byte for byte against files written by the
> Android app's own code, and the whole viewer is tested on a demo vault. Signing in to
> Telegram and downloading from it could not be tried here (it needs a Telegram account and a
> login code), so treat the first run with Telegram as a trial. Opening a **folder** of `.ptg`
> files does not depend on Telegram at all.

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
   Videos, Favourites, albums and people, a search box, and a size slider.

| In the viewer | |
|---|---|
| Open | Click a thumbnail |
| Next / previous | → / ←, or the arrow buttons |
| Zoom, pan | Mouse wheel or + / −; drag to pan; double-click switches between fitted and actual size (0 or F refits) |
| Details | **I**: name, dates, size, dimensions, album, how it was backed up |
| Video | Space plays or pauses; the bar below seeks and sets the volume |
| Save a copy | *Save copy…* writes the decrypted original after checking every part and its SHA-256 |
| Close | Esc |

Pictures newer than the phone's last index are found too: an upload that the latest catalog
doesn't list yet is discovered from the file itself and marked **NEW**.

**New uploads appear by themselves.** While the gallery is open, the program looks for uploads
the phone made meanwhile every 20 seconds (one small request to Telegram when nothing is new)
and adds them without reloading; the **⟳** button looks right now. This is polling, not an
instant push, so allow up to about 20 seconds after the phone finishes an upload. Edits and
deletions made on the phone only show after *Settings → Reload the backup*, because they live in
the phone's index; the program tells you when the phone has written a newer one.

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
| `cache\<vault id>\` | Thumbnails, encrypted with a key derived from your vault key |
| `remembered-vault-key.bin` | Only if you tick *Keep this PC unlocked*; protected with DPAPI |

The *api_hash*, the Telegram session and the remembered key are protected with DPAPI, which
ties them to your Windows account. That stops other users and a copied data folder, but **not** malware or
someone signed in as you; the same is true of the phone's protections. *Lock* forgets the key at
once, and deleting the `data` folder removes everything. The passphrase and recovery key are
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
| `ptg-core` | The `.ptg` format: containers, keys, catalog, streaming reader. No UI, no network |
| `ptg-telegram` | Reading the backup chat over MTProto (grammers), as a random-access reader |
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
screenshots: `CLOUDGALLERY_TEST_PASSPHRASE`, `_FILTER`, `_SEARCH`, `_THUMB`, `_INFO`, `_OPEN`.
They are compiled out of release builds.
