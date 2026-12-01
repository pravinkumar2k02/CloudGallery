# Recovery guide

## Before you need it

Check **Settings, Encryption**:

* **Recoverable backup:** you can restore on a new phone with your **passphrase** or your
  **recovery key**. Keep at least one of them somewhere that does not depend on this phone,
  such as a password manager on another device or a printed copy in a safe place.
* **Device-bound:** only this installation can open the backup. Reinstalling, clearing app
  data, factory resetting or losing the phone makes it **permanently unreadable**. Choose
  **Add recovery passphrase** now if you want to be able to recover.

Nobody (not Telegram, not the developer) can recover your files without your secret.

It's a good idea to do a test restore of one photo after your first backup.

## Deleted a photo or video from your phone?

Its backup isn't touched. In **Backup, Restore** it shows **Backed up · Deleted from device**,
with a preview from the encrypted backup. Tap it to open it (it's downloaded into the app's
private storage), then tap **Restore to device**. Or select several (long press) and choose
**Restore to device…**.

## Restore on a new phone

1. Install the app and complete the introduction.
2. **Backup tab, Finish setting up:** add your Telegram API ID and hash
   (see [TELEGRAM_SETUP.md](TELEGRAM_SETUP.md)), then sign in to the **same** Telegram account.
3. You don't need to set up new encryption to restore.
4. Open **Backup, Restore** and tap **Load from Telegram**.
5. When asked, type your passphrase or recovery key in the single field. The app tells them
   apart by itself. Spaces, dashes, lower case, and the letters O/0 and I/L/1 are forgiven
   in recovery keys.
6. Loading brings the whole backup index with its albums, checks that Telegram still has each
   file, and fetches small encrypted previews for the newest items. It doesn't download whole
   photos or videos. You can leave the screen or turn it off; a notification shows progress
   and has a **Cancel** button. A cancelled or interrupted load can be resumed.
7. Browse by Timeline, Photos, Videos, Albums or People. **Tap** an item to open it; it's
   downloaded and verified first, and the decrypted copy stays inside the app. **Long press**
   to select items. If your network settings don't allow the current connection (for example
   mobile data with Wi-Fi only, or while roaming), you'll be asked first.
8. To put items in your phone's gallery, select them and tap **Restore to device…**, or open
   one and tap **Restore to device**. Choose what to do with items already on the phone:
   * **Skip it** (default): identical files, compared by content, are not exported again.
   * **Keep both:** always export another copy.
   * **Replace:** replaces a same-named file **this app exported before**. Android doesn't
     let the app replace other apps' files, so both are kept and you're told.
9. Decrypted copies expire after a day. **Clear decrypted previews** removes them at once.

Android decides which original details it keeps on export. Files go back to their original
folder when Android allows it (for example DCIM or Pictures), otherwise to
`Pictures/CloudGallery` or `Movies/CloudGallery`.

If you set up a new device with your old passphrase through Restore, that device continues
the same backup vault, and new uploads from it join the same backup.

## What the labels mean

| Label | Meaning |
|---|---|
| Backed up · On this device | The phone has the same file, and Telegram has the backup |
| Backed up · Deleted from device | The phone's copy was deleted; the backup is intact |
| Backed up · No access to the device copy | The app can no longer see the phone's copy (for example after limiting photo access) |
| In backup | It's in your backup, and this phone has never had it |
| Remote file unavailable | A Telegram message holding it no longer exists |
| Corrupted backup | The data in Telegram fails its integrity check |

## When something goes wrong

| Message | What it means | What to do |
|---|---|---|
| "That passphrase or recovery key doesn't open this backup" | Wrong secret, or the backup belongs to a different vault | Check capitals and spaces in the passphrase. Try your recovery key. If you changed your passphrase, use the **newest** one |
| "This backup needs its passphrase or recovery key", also after entering it, with a note about a device-bound key | The backup is device-bound | It can only be opened on the original installation |
| "No backup index was found in this chat" | No index in the chosen chat | Check you're signed in to the right account. If you used a private channel, choose it under Settings, Telegram account, then run a **Recovery scan** |
| "The backup index is damaged" | Every index failed its integrity check | Run a **Recovery scan** |
| "… newer damaged index(es) were skipped" | The newest index was damaged; an older one was used | Items added after that older index may be missing; run a **Recovery scan** to find them |
| "Part of this backup was deleted from Telegram" | A message was removed | If the original is still on a device, back it up again. Otherwise that item can't be restored |
| "The downloaded data failed its integrity check" | The data was damaged or altered; nothing was saved | Try again. If it keeps failing, that copy is unusable |
| "This backup uses format version …" | Created by a newer app | Update the app |
| "Not enough free storage" | A restore needs room for the encrypted download **and** the decrypted file | Free space, or restore fewer large videos at once |
| "The device security key is no longer valid" | Android discarded the key (rare, for example after some system changes) | Recoverable: open Restore and enter your secret. Device-bound: the backup can't be opened |

## Recovery scan

**Backup, Restore, Recovery scan** compares this phone, your backup index and the files in
Telegram. If the index is lost or damaged, it rebuilds it by reading the encrypted header of
each backup file (only the first part of each item). It needs your secret for backups this
phone doesn't have the key for.

| Group | Meaning | What you can do |
|---|---|---|
| Protected | On the phone and in the backup, or backed up while the phone copy can't be checked | Nothing needed |
| Deleted from device | The backup is intact, the phone's copy is gone | **Restore** |
| Missing from Telegram | The phone has the file, but part of the backup is gone or damaged | **Back up again** (your size limit, network and encryption settings apply) |
| Discovered in Telegram | A backup your index didn't have yet; it has been added | **Restore** |
| Not backed up | A file on the phone with no backup | **Back up now** |
| Unrecoverable | Neither the phone nor Telegram has a usable copy | **Remove entry…**, after confirmation |

You can **Cancel scan** at any time, from the screen or its notification. Results found so far
are kept, nothing is deleted, and items not checked yet are never called missing. Then choose
**Resume scan** to continue where it stopped, or **Start new scan**.

The scan also reports backups with missing parts, which can't be rebuilt, and files that are
damaged or belong to a vault your secret doesn't open. It can bring back items you had deleted
from the backup if their files are still in the chat. It can't restore people groups, or items
uploaded in device-bound mode before you added a passphrase (on a different device). When it
rebuilds from files alone, each item goes into the album recorded when it was uploaded; if the
same file was also in a second album, that second membership isn't rebuilt.

## What can't be recovered

* Files deleted from Telegram, when no copy remains on a device.
* Anything in a recoverable backup if you lose **both** the passphrase and the recovery key.
* A device-bound backup after the original installation is gone.
