# Threat model

## What is protected

| Asset | Sensitivity |
|---|---|
| Photo and video content, including EXIF and location | High |
| File names, folders, albums, dates | High |
| Face embeddings and person names | Very high (biometric-derived) |
| Vault master key, passphrase, recovery key | Critical |
| Telegram session and API credentials | High |

## Actors and trust

* **Trusted:** the Android OS and its Keystore on an uncompromised, locked-down device; this
  app's code and its dependencies (including the prebuilt TDLib).
* **Not trusted with content:** Telegram's servers and anyone who gains access to the
  Telegram account; the network; other apps; someone who picks up the device.

## Threats and mitigations

| Threat | Mitigation | Verified by | Residual risk |
|---|---|---|---|
| **Telegram, or someone in the account, inspects stored files** | AES-256-GCM before upload; names, dates, places, albums, people and preview thumbnails only inside encryption; thumbnails padded to a fixed length; random file names; constant captions | `nothing sent to telegram contains plaintext content or sensitive metadata`; `ciphertext exposes neither metadata nor content` | Offline passphrase guessing in recoverable mode; metadata listed below |
| **Network interception** | Content is already encrypted before TDLib's own transport encryption; the app uses no other network service; cleartext HTTP is disabled | Design | Traffic analysis reveals Telegram use, timing and volume |
| **Accidental public upload** | Only Saved Messages, or a channel or group you created with no public username, no linked discussion and no other member. Re-checked before every backup run | `a destination that is no longer private receives nothing` (fake gateway). The TDLib eligibility check has **not** been exercised against a live account | Someone added between the check and the upload would see ciphertext only |
| **Modified encrypted files** | GCM tags, header binding, strict structure checks, trailer HMAC, ciphertext SHA-256 from the catalog, whole-file SHA-256 | Every single byte flipped is rejected; restore tamper tests | None for integrity without the key. Telegram can still delete or withhold files |
| **Replayed, missing, reordered or substituted chunks or parts** | Chunk AAD binds object, part, position, count, length and header; reader demands exact sequence; object assembly demands parts 0..n-1 of one object | `ContainerTest` reorder, replay, removal, truncation and substitution cases | None without the key |
| **Old catalog replayed** | Sequence numbers, hash chain, tombstones; the sealed sequence must match the file name | Sequence check; damaged-newest fallback tests | A **new device cannot detect** that Telegram removed the newest catalog and only an older, genuine one remains. The recovery scan finds parts that still exist |
| **Stolen device while locked** | Android file-based encryption; Keystore-sealed keys; SQLCipher database; nothing in cloud backup or device transfer; optional app lock | `databaseIsEncryptedOnDiskAndRecoversFromKeyLoss` (device test) | Depends on the screen lock's strength and on the device's patch level |
| **Someone using your unlocked phone** | Optional app lock; optional keystore-proven authentication before restore and previews; screenshots blocked when locked mode is on | App lock tests with a scripted authenticator. The real `BiometricPrompt` has **not** been tested with enrolled biometrics | Without app lock, everything visible in the app is visible. Originals are visible in any gallery app |
| **Application log leakage** | Single redacting logger; exception messages dropped; verbose logs stripped; TDLib native logging off; ML Kit telemetry sender removed from the manifest | `only SafeLog writes to logcat`; redaction tests; merged-manifest inspection | OS-level or vendor logging outside the app's control |
| **Decrypted previews on the phone** | Thumbnails sit in app-private storage until their backup is deleted, and opened items in app-private cache storage for at most 24 hours; neither is in Android backups; temporary copies for thumbnails are deleted at once | `deleting the original keeps its backup...`; `older backups preview small photos by themselves...`; `clearing previews removes every decrypted file` | An attacker with access to this app's private storage (rooted device) can read them |
| **Database inspection (extracted storage)** | SQLCipher with a Keystore-sealed random key | Device test reads the raw file | An attacker running code as this app can use the Keystore key |
| **Secrets in saved UI state** | Phone, code, password, passphrase and recovery inputs are not saved to instance state; those screens set `FLAG_SECURE` | Code review | Keyboard apps can see what you type. Copying the recovery key exposes it to the clipboard |
| **Policy bypass: uploading over mobile data** | Fail-closed transport detection; check before start, before each part and continuously during upload; client taken offline before cancelling | Wi-Fi-only, mid-upload network switch and setting-change tests (fake gateway, controlled network) | Not tested against live TDLib. Sign-in while the app is in use, and downloads, loads and recovery scans the user allowed (by setting or one-time confirmation), can use mobile data |
| **Hostile downloaded data (parser abuse)** | Bounded header, metadata, chunk and decompression sizes; KDF limits enforced before derivation | `weak or absurd parameters ... are refused`; truncation tests | Bugs in platform decoders when previewing restored media |
| **Fake mode mistaken for real backup** | Fake implementation exists only in the debug source set, needs an opt-in flag, and shows a permanent banner | Release APK inspection: the fake class and its strings are absent (only the banner's text is compiled in, so a fake could never run unlabelled); source hygiene test | A debug build with the flag set does not back anything up |

## Explicit limitations

* A **compromised or rooted device**, or malware with accessibility or screen-capture access,
  can capture plaintext and secrets while the app is using them.
* An **unlocked device** can expose decrypted content.
* **Telegram metadata** reveals that your account stored encrypted files; their approximate
  sizes and upload times; random object identifiers and part counts (from file names and
  headers); whether each part belongs to a photo or a video (header category); which files
  are catalogs; and, in recoverable mode, the key-derivation parameters and salts.
* **Telegram, or you, can delete messages.** The app can detect this but cannot undo it.
* **Lost recovery secrets cannot be recovered** by anyone.
* **Face grouping makes mistakes:** false matches and missed matches both happen. Accuracy
  differs across people and photo conditions, and has not been benchmarked here.
* Secure erasure of flash storage cannot be guaranteed.
* The app depends on third-party prebuilt native code (TDLib, SQLCipher, LiteRT, ML Kit).
* **This is not a replacement for a professionally audited backup system.** Keep a second,
  independent copy of anything you cannot afford to lose.

## Not addressed

Coercion; hiding the fact that you use this app or Telegram; protection against the Telegram
account itself being taken over beyond content confidentiality (an attacker could delete the
backup); multi-user sharing.
