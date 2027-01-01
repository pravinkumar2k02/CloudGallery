# Privacy

Cloud Gallery is an independent app (1.0.0 was called Private Telegram Gallery). It is not made or endorsed by Telegram or
Google. There is no developer server: the app talks to Telegram, using your own account, and to
GitHub, only to look for and download app updates (see *App updates* below).

## What runs while the app is closed

With *Back up while the app is closed* on, the app connects to Telegram in the background to
upload new items, within your network settings. With it off, uploads happen only while the app
is on screen.

If face grouping is on, *Group faces while the app is closed* lets it carry on in the
background too. It runs entirely on the phone and sends nothing anywhere. With it off, faces
are grouped only while the app is on screen.

## App updates

*Settings → App updates* contacts **github.com**, but only when you tap *Check for updates*, or
every day if you switch on *Check automatically* (off by default). A check asks GitHub for the
newest release of this app; the request carries the app's name and version and, as with any web
request, your IP address, which GitHub can see. It does not include anything about your photos,
your Telegram account or your backup. Downloading an update fetches the APK from GitHub and
nothing is installed without your confirmation.

No GitHub account or key is used or sent. Versions 1.9.0 to 1.10.2 could store a GitHub access
token, for the time the repository was private; 1.10.3 erases it when it starts. GitHub's own
privacy statement applies to these requests.

## What stays on your phone

* Your original photos and videos. Backup never changes or deletes them.
* Small thumbnails of backed-up items are kept in the app's private storage (at most 500 MB,
  left out of Android backups) until their backup is deleted, so that they show at once. Each
  is made from the file on your phone, or decrypted from your backup if the file isn't there.
* Items you open or restore are kept, decrypted, in the app's private cache for up to 24
  hours, or until you clear them. Android may delete cache files sooner.
* Face data, from still photos only; videos are never analysed. Face images are never saved.
  The numeric face measurements, group names and your corrections are kept in an encrypted
  database. Updating from 1.0.0 deletes the face data it took from videos.
* The local index of your library, backup history and settings.
* Encryption keys, sealed by Android's secure key storage.
* Your Telegram session.
* Your passphrase and recovery key are **never stored at all**.

## What is sent to Telegram

* **Encrypted** photo and video files, and an **encrypted** index of your backup.
  Inside the encryption: the file itself (including any location data in it), its name,
  folder, album, dates and size, a small preview thumbnail, and, if you allow it, the names
  you gave people. Message captions are fixed labels that say nothing about your files.
* Telegram **can** see: that your account stored these files, their approximate sizes and
  upload times, random identifiers, whether each part belongs to a photo or a video, and
  technical settings used to protect your passphrase (not the passphrase).
* When you sign in, your **phone number, login code and any two-step password** are processed
  by Telegram's client library to sign in to your account. The app does not save or log them.
* TDLib also sends Telegram standard client information: your API ID, device model,
  Android version, app version and language.

Telegram's own privacy policy applies to your Telegram account.

## What the app does not do

* No ads, analytics or crash-reporting services.
* No contact upload, and no access to contacts.
* No location tracking. The optional "media location" permission only lets the app read the
  location already stored **inside your own photos**, so your encrypted originals keep it.
  Without it, Android hands the app copies with location removed, and your backup will be
  missing it.
* No cloud face recognition. Faces are found with Google ML Kit and compared with a bundled
  model, both running on the phone. ML Kit includes a component that sends Google usage
  metrics; this app **removes that sender** from its manifest. ML Kit is a closed-source
  Google library, so this relies on how it is built today.

## Your controls

* **Choose what is backed up:** all albums or chosen ones, exclude individual items, set a
  maximum file size, or use manual backup only. Cloud backup is off until you set up
  encryption.
* **Choose when:** Wi-Fi only is the default. Roaming is off. Mobile data needs your
  confirmation, and you can set per-item and daily limits.
* **Face grouping** is off until you read the notice and turn it on. Name, merge, split,
  hide, remove, delete groups, rebuild, or delete all face data. None of this deletes photos.
* **Person names in your backup:** turn off "Include person names in the encrypted index".
* **Location when exporting:** you can remove it from exported copies. If it can't be removed
  reliably for a file type, nothing is exported. Your encrypted backup keeps the original.
* **Delete backups:** delete selected items from the backup, or everything the app uploaded
  (three confirmations). **Deleted backups cannot be recovered.**
* **Remove local data:** uninstalling the app or clearing its data removes keys, session and
  index. In device-bound mode this makes the backup permanently unreadable.

The in-app **Privacy dashboard** (Settings, Privacy dashboard) summarises this and provides
these deletion controls.

## The Windows viewer

The Windows program is a separate download and runs on your PC. It has no server of its own and
no analytics. It talks to Telegram, using your own account and your own API ID, only when you
choose Telegram as the source (opening a folder of files needs no network at all). Telegram then
sees what it sees from the phone app, including client information: your API ID, the kind and
version of Windows, a software version and your language.

* **Uploading** (from 1.10.0) happens only when you choose pictures, videos or a folder and
  confirm. Each file is encrypted on the PC first and sent to the chat or folder your backup is
  in. Inside the encryption are the file itself (including any location data in it), its name,
  dates and size, the album name you typed, and a small preview when one can be made. Your
  original files are not changed.
* **Deleting:** the program never edits or deletes anything that was already in your backup. It
  deletes only what it has just sent itself, when that upload fails or you cancel it.
* **Your passphrase and recovery key** are typed in on the PC and used there; they are never
  saved. If you tick *Keep this PC unlocked*, the key they unlock is saved, protected by your
  Windows account.
* **What stays on the PC:** your Telegram session and API details, the list of your backup's
  files, settings, and encrypted thumbnails. Decrypted media stays in memory except for copies
  you choose to save. Everything the program stores lives in the `data` folder beside it, or in
  your Windows account's local app data if it can't write there; you can delete it.
* **Optional password** (from 1.11.0): with one set, the program shows nothing and doesn't
  contact Telegram until you enter it, and the saved session, API hash, file list and key are
  encrypted with it as well. *Forgot password?* erases what is saved on that PC, not your backup.

See [windows/README.md](windows/README.md).

## Face data

Faces can identify people and are sensitive. If your photos include other people, think about
whether grouping them is appropriate and lawful where you live. Face grouping is imperfect and
can group different people together.
