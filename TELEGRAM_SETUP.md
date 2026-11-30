# Telegram setup

The app signs in as **you**, with your phone number, through TDLib (Telegram's client
library). It does not use a bot. Telegram requires every client application to identify
itself with its own **API ID** and **API hash**. None are included.

> **Check your organisation's rules first.** On the network where this app was developed,
> a corporate web filter blocks Telegram's websites (category "Text and Media Messaging").
> If you are on a work device or network, confirm that using Telegram, and uploading personal
> media from that device, is allowed before you sign in. Don't try to get around a block.

> **Not verified here.** Because of that block, the current pages at my.telegram.org and
> core.telegram.org could not be checked while writing this. The steps below follow
> Telegram's long-standing process; wording on the site may differ. Follow what Telegram shows.

## 1. Get your API ID and API hash

1. In a web browser, open `https://my.telegram.org`.
2. Enter your phone number in international format. Telegram sends a confirmation code,
   usually to your Telegram app. Enter it.
3. Choose **API development tools**.
4. If you haven't created an application yet, fill in the form (an app title and a short
   name; platform Android).
5. Copy **App api_id** (a number) and **App api_hash** (32 hexadecimal characters).

Rules:

* Read and follow Telegram's **API Terms of Service** shown on that site.
* These identify **your** application. Don't share them, publish them, or commit them.
* Use only your own account, with an app you are responsible for. Telegram may limit or ban
  accounts or API IDs that misuse the API.

## 2. Give them to the app

**Option A (recommended): in the app.** Open **Backup, Finish setting up, Telegram API
credentials**, paste both values and save. They are stored on the device, sealed with an
Android Keystore key.

**Option B: at build time.** Put them in `local.properties` (git-ignored):

```properties
telegram_api_id=1234567
telegram_api_hash=0123456789abcdef0123456789abcdef
```

You can also pass them as Gradle properties (`-Ptelegram_api_id=...`). Values entered in the
app override build values.

Warnings about option B:

* Values compiled into an APK can be extracted by anyone who has the APK.
* `local.properties` is not committed to git, **but file-sync tools still copy it**. If the
  project folder is inside OneDrive, Dropbox or similar (the original development copy was in
  a corporate OneDrive), the values are uploaded there. Prefer option A, or move the project
  out of synced folders.

## 3. Sign in

1. **Backup, Sign in to Telegram.**
2. Choose your country and enter your phone number.
3. Enter the login code. Telegram usually sends it to your other Telegram apps; the screen
   says how it was sent. **Resend** becomes available when Telegram allows it.
4. If your account has **two-step verification**, enter that password.
5. Telegram may sometimes ask for a **login email address** or an emailed code.

Messages you may see:

| Message | Meaning |
|---|---|
| Wait *N* minutes | Telegram's flood protection. The app disables the button until then. Don't retry from elsewhere to force it |
| Code expired / isn't right | Request a new code, or retype it |
| API ID or hash rejected | Check the values in API setup |
| Update the app | Telegram requires a newer TDLib; update the `tdl-coroutines-android` version |
| No account for this number | Create the account in an official Telegram app first |
| Session ended | The session was terminated (for example from another device) or expired. Sign in again |

You can see and end this app's session in an official Telegram app under **Settings, Devices**.

## 4. Where backups go

**Saved Messages** by default. Under **Settings, Telegram account, Show eligible chats** you
can pick a private channel or group **that you created, with no public username, no linked
discussion and no other member**. The app checks this again before each backup run and stops
if the chat no longer qualifies. Public chats and chats with other people are never offered.

Files appear as documents named like `ptg_<random>_0_<random>.ptg` with the caption
`PTG1 M` (media) or `PTG1 C` (index). **Don't rename, forward-and-delete or delete them** if
you want to restore.

## 5. File size and rate limits

* TDLib 1.8.70, as exposed by the wrapper used here, provides **no option or call that reports
  the maximum upload size**, and Telegram's documentation could not be checked from the
  development network. The app therefore hard-codes no Telegram limit. It splits media into
  its own **256 MiB parts**, and if Telegram rejects a file as too large it halves the part
  size and tries again (down to 4 MiB).
* Telegram applies **flood-wait** limits. The app waits exactly as long as asked (plus one
  second), for all uploads, and doesn't retry sooner.

## 6. Development without Telegram

Set `ptg.fakeTelegram=true` in `local.properties` and build a **debug** variant. A red
banner shows **FAKE TELEGRAM MODE**. Any valid phone number works; the code is `12345`
(`00000` = expired). Numbers ending in `2` also need the password `fake-password`; numbers
ending in `429` simulate a flood wait. "Uploads" are only copied into a private folder.
**Nothing is backed up.** Release builds don't contain this code.

## What has been tested

The sign-in state machine, upload confirmation and error handling are tested against the fake
implementation. The real TDLib library was loaded on an emulator **offline**, where it reached
the "enter phone number" state with placeholder credentials. **No real Telegram sign-in,
upload, download or deletion has been performed.** Before relying on the app, test with your
own account: sign in, back up a few unimportant files, check them in Saved Messages, and
restore them.
