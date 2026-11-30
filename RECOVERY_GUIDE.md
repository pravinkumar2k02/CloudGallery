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

## Restore on a new phone

1. Install the app and complete the introduction.
2. **Backup tab, Finish setting up:** add your Telegram API ID and hash
   (see [TELEGRAM_SETUP.md](TELEGRAM_SETUP.md)), then sign in to the **same** Telegram account.
3. You don't need to set up new encryption to restore.
4. Open **Backup, Restore** and tap **Load from Telegram**.
5. When asked, type your passphrase or recovery key in the single field. The app tells them
   apart by itself. Spaces, dashes, lower case, and the letters O/0 and I/L/1 are forgiven
   in recovery keys.
6. Browse by Timeline, Photos, Videos, Albums or People. Select items and tap **Download**.
   If your network settings don't allow the current connection (for example mobile data with
   Wi-Fi only, or while roaming), you'll be asked first.
7. Tap an item marked **Ready to view** to preview it. The decrypted copy stays inside the app.
8. To put items in your phone's gallery, select them and tap **Export**. Choose what to do
   with items already on the phone:
   * **Skip it** (default): identical files, compared by content, are not exported again.
   * **Keep both:** always export another copy.
   * **Replace:** replaces a same-named file **this app exported before**. Android doesn't
     let the app replace other apps' files, so both are kept and you're told.
9. When finished, use **Clear decrypted previews**.

Android decides which original details it keeps on export. Files go back to their original
folder when Android allows it (for example DCIM or Pictures), otherwise to
`Pictures/PrivateTelegramGallery` or `Movies/PrivateTelegramGallery`.

If you set up a new device with your old passphrase through Restore, that device continues
the same backup vault, and new uploads from it join the same backup.

## When something goes wrong

| Message | What it means | What to do |
|---|---|---|
| "That passphrase or recovery key doesn't open this backup" | Wrong secret, or the backup belongs to a different vault | Check capitals and spaces in the passphrase. Try your recovery key. If you changed your passphrase, use the **newest** one |
| "This backup needs its passphrase or recovery key" after entering it | The backup is device-bound | It can only be opened on the original installation |
| "No backup index was found in this chat" | No catalog in the selected chat | Check you're signed in to the right account. If you used a private channel, select it under Settings, Telegram account, then use **Recovery scan** |
| "The backup index is damaged" | Every catalog generation failed its integrity check | Use **Recovery scan** |
| "Loaded … damaged index(es) were skipped" | The newest catalog was damaged; an older one was used | Items added after that older index may be missing; run **Recovery scan** to find them |
| "Part of this backup was deleted from Telegram" | A message was removed | If the original is still on a device, back it up again. Otherwise that item can't be restored |
| "The downloaded data failed its integrity check" | The data was damaged or altered; nothing was saved | Try again. If it keeps failing, that copy is unusable |
| "This backup uses format version …" | Created by a newer app | Update the app |
| "Not enough free storage" | A restore needs room for the encrypted download **and** the decrypted file | Free space, or restore fewer large videos at once |
| "The device security key is no longer valid" | Android discarded the key (rare, for example after some system changes) | Recoverable: open Restore and enter your secret. Device-bound: the backup can't be opened |

## Recovery scan

If the index is lost or damaged, **Recovery scan** reads every backup file's encrypted header
in the chat (only the first 64 KB of one part per item) and rebuilds the list. It's slower,
needs your secret, and reports:

* **Recovered:** items with all parts present.
* **Incomplete:** items with at least one missing part; they can't be restored.
* **Unreadable:** damaged, or belonging to a vault your secret doesn't open.

A recovery scan can bring back items you had deleted from the backup if their files still exist
in the chat, and it can't restore person groups or items uploaded in device-bound mode before
you added a passphrase (on a different device).

## What can't be recovered

* Files deleted from Telegram.
* Anything in a recoverable backup if you lose **both** the passphrase and the recovery key.
* A device-bound backup after the original installation is gone.
