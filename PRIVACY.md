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

If you add a GitHub access token (only needed while the repository is private), it is stored
encrypted on this phone, sent only to `api.github.com` and never to the file servers GitHub
redirects to, and you can remove it at any time. GitHub's own privacy statement applies to
these requests.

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
choose Telegram as the source (opening a folder of files needs no network at all), and it only
reads: it never uploads, edits or deletes anything. Your passphrase or recovery key is typed in
on the PC, used there, and kept only if you tick *Keep this PC unlocked*, protected by your
Windows account. Decrypted media stays in memory except for copies you choose to save. Thumbnails
cached on disk are encrypted. Everything it stores lives in the `data` folder beside the program,
which you can delete. See [windows/README.md](windows/README.md).

## Face data

Faces can identify people and are sensitive. If your photos include other people, think about
whether grouping them is appropriate and lawful where you live. Face grouping is imperfect and
can group different people together.
