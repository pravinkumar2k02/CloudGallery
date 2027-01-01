# Security design

This describes what the code does today. **It has not had an independent security audit.**
Treat it as a carefully built prototype, not as a certified backup product, and keep another
copy of anything irreplaceable.

See [THREAT_MODEL.md](THREAT_MODEL.md) for what this does and does not protect against.

## Principles

1. Telegram receives only ciphertext produced on the device. TDLib's transport encryption is
   not relied on for confidentiality of content.
2. Every ciphertext is authenticated. Unverified plaintext is never made visible.
3. Failures stop the operation. Nothing falls back to a weaker mode (no unencrypted upload,
   no silent mobile-data use, no fake upload in production, no export with location when
   removal was requested but could not be verified).

## Key hierarchy

```
Passphrase --Argon2id(salt, m, t, p)--> K_pass --+
Recovery key (160 random bits) ------------------+--HKDF--> slot key --AES-GCM--> wraps VMK  ("key slot")

VMK (256 random bits, one per vault)
 |-- sealed by an Android Keystore AES-256-GCM key (on-device copy)
 `-- HKDF(salt = vaultId, "ptg/v1/dek-wrap") --> KEK
        `-- wraps one random 256-bit data key (DEK) per container part
                |-- HKDF "ptg/v1/content"    --> chunk encryption
                |-- HKDF "ptg/v1/metadata"   --> metadata encryption
                `-- HKDF "ptg/v1/integrity"  --> trailer HMAC
```

* HKDF is HKDF-SHA-256 (RFC 5869).
* A **fresh DEK is generated every time a part is encrypted**, including retries. Resuming
  after a failure can therefore never reuse a (key, nonce) pair.
* Every AES-GCM operation uses a fresh random 96-bit nonce. A DEK is used for at most a few
  hundred chunks plus one metadata block. The KEK wraps one DEK per part, far below the
  2^32 random-nonce bound.
* Key material is held in byte arrays that are zeroed after use where the code controls the
  lifetime. The JVM may keep copies it does not expose; this is best effort. Passphrases
  pass through immutable `String`s in the UI and cannot be reliably zeroed.

## Protection modes

| | Device-bound (Mode A) | Recoverable (Mode B) |
|---|---|---|
| On-device VMK copy | Sealed by Android Keystore | Same |
| Portable key slots in ciphertext | **None** | Passphrase slot, optional recovery-key slot |
| Restore on another device | **Impossible** | With passphrase or recovery key |
| Lost app data or device | Backup unrecoverable | Recoverable if you kept a secret |

A Mode A vault can be upgraded to Mode B. The VMK does not change. Parts uploaded before the
upgrade contain no slots; they are recovered through the new catalog, which does. A recovery
scan (no catalog) cannot open pre-upgrade parts on a new device.

**Changing the passphrase** re-wraps the same VMK. New uploads and the next catalog carry the
new slots. Parts uploaded earlier still contain the old slots, so someone who has both those
files and the old passphrase can still open them. To revoke an exposed passphrase, delete the
backup and upload it again with a new vault.

## Passphrases and key derivation

* Argon2id 1.3 from Bouncy Castle. Passphrases are NFKC-normalised, then UTF-8 encoded.
* Parameters are calibrated on the device to take about 250 to 750 ms: 46 MiB memory when the
  heap allows (otherwise 19 MiB), iterations scaled to the target.
* Floor 19 MiB / 2 iterations (the OWASP minimum). Ceiling 256 MiB / 24 iterations. Values
  outside this range in a downloaded header are refused **before** any derivation, so a
  tampered file cannot force an out-of-memory or extremely slow derivation.
* Very slow devices may exceed 750 ms because the floor is never lowered. Very fast devices
  may stay below 250 ms if they reach the iteration ceiling.
* Salts (16 bytes) and parameters are stored. Passphrases, derived keys and recovery keys are
  never stored.
* The strength check requires at least 12 characters and rejects obvious patterns. It is not
  an entropy guarantee. **Anyone holding your encrypted files can guess passphrases offline**,
  limited only by Argon2id and the strength of your passphrase.

**Recovery key format:** 20 random bytes as 32 Crockford base32 characters (no I, L, O, U),
followed by a 4-character checksum from `SHA-256("ptg-recovery-key-v1" || key)`, shown as nine
groups of four. It is shown once, and cloud backup is enabled only after three randomly chosen
groups are typed back and the "cannot be recovered" notice is acknowledged.

## The `.ptg` container, version 1

All integers are big-endian. Code: `core-crypto/.../ContainerFormat.kt`.

### Preamble and header (plaintext, authenticated)

| Field | Size | Notes |
|---|---|---|
| magic | 4 | `89 50 54 47` |
| formatVersion | u16 | `1` |
| algorithmId | u8 | `1` = AES-256-GCM chunks, HKDF-SHA-256, HMAC-SHA-256 trailer |
| containerType | u8 | `1` media part, `2` catalog |
| headerLength | u32 | at most 8192 |
| vaultId | 16 | random |
| objectId | 16 | random, one per object version |
| category | u8 | `1` photo, `2` video, `3` catalog |
| partIndex, partCount | u32, u32 | |
| chunkSize | u32 | 4 KiB to 8 MiB; the app uses 1 MiB |
| totalChunks | u32 | across all parts of the object |
| firstChunk, partChunkCount | u32, u32 | chunks held by this part |
| totalPlaintextSize | u64 | whole object |
| keySlotCount | u8 | 0 to 4 |
| per slot | | type u8 (1 passphrase, 2 recovery key); memoryKiB u32; iterations u32; parallelism u8; saltLength u8; salt; nonce[12]; wrappedVmk[48] |
| dataKeyNonce | 12 | |
| wrappedDataKey | 48 | AES-GCM(KEK, DEK); AAD = `"PTGK"`, version u16, type u8, category u8, vaultId, objectId, partIndex u32 |

The reader checks that the fields are mutually consistent (for example, that `totalChunks`
matches the size and chunk size, and that the last part ends exactly at `totalChunks`) and
that re-encoding the parsed header reproduces the stored bytes.

Slot wrapping: `slotKey = HKDF(secret, salt = slot.salt, "ptg/v1/slot-wrap")`, where `secret`
is the Argon2id output or the recovery key; AAD = `"PTGS"`, vaultId, type u8, memory u32,
iterations u32, parallelism u32, salt.

### Encrypted metadata

`nonce[12]`, `length u32` (at most 1 MiB), ciphertext with tag. AAD = SHA-256 of preamble,
length and header. For media it is JSON describing the object: object id, version, previous
version, kind, size, plaintext SHA-256, chunk and part sizes, part count, and the original
file name, MIME type, folder, album and album id, timestamps, dimensions, duration,
favourite flag, and whether location may have been redacted by Android. Names, folders, dates
and albums appear **only** here and in the encrypted catalog. EXIF, including GPS, stays
inside the encrypted content.

Since 1.1.0 the first part's metadata also carries a JPEG thumbnail: at most 320 px and
30 KB, Base64, padded with zeros so that its length, together with the written dimensions,
is the same for every picture. It's encrypted and authenticated exactly like the rest of the
metadata, so a preview can be shown after downloading only the first bytes of that part.
Nothing extra is uploaded, and message captions are unchanged. A thumbnail that fails to
decode as a small JPEG is ignored. 1.0.0 parts have no thumbnail.

### Chunk records (repeated `partChunkCount` times)

`chunkIndex u32`, `plainLength u32`, `nonce[12]`, `ciphertext[plainLength + 16]`.

`bindingHash = SHA-256(preamble..header || metaNonce || metaLength || metaCiphertext)`

Chunk AAD: `"PTGC"`, version u16, bindingHash, objectId, category u8, partIndex u32,
chunkIndex u32, totalChunks u32, plainLength u32, isLastChunkOfObject u8.

The reader also requires `chunkIndex == firstChunk + i` and the exact length implied by the
header. This rejects modified, reordered, duplicated, removed or substituted chunks, whether
they come from this object or another one.

### Trailer (integrity information)

`"PTGE"`, `chunkCount u32`, `HMAC-SHA-256(integrityKey, bindingHash || chunkCount || tag_0 .. tag_n)`.
No bytes may follow. This detects truncation and appended data.

### Whole-object verification

`ObjectDecryptor` accepts only parts 0..n-1 with the expected object id, contiguous chunk
ranges and matching sizes. It writes to a `.partial` file in app-private storage and renames
it into place only after every tag, every trailer, the total length and the whole-file
SHA-256 verify. On any failure or cancellation the partial file is deleted. Leftovers from a
killed process are removed at the next start.

Each chunk is authenticated before its bytes are written, but **a part is trustworthy only
when decryption returns successfully.** Code that calls `ContainerReader.decrypt` directly
must discard its output on any exception.

### Bounded memory

Encryption and decryption use buffers of one chunk (1 MiB) each, whatever the file size.
Hashing uses a 128 KiB buffer. Large media is split into parts (256 MiB of plaintext by
default) encrypted one at a time, so temporary storage is bounded by about one part during
upload. Restoring needs room for all ciphertext parts plus the plaintext, checked first.

### Versioning and migration

Readers reject unknown `formatVersion` or `algorithmId` values with "unsupported format"
instead of guessing. A future version must use a new version number, keep version 1 reading
support, and treat re-encryption as an explicit user action. The catalog JSON has its own
`schema` number with the same rule.

### The catalog

A container of type 2 whose plaintext is gzip-compressed JSON: vault id, a strictly
increasing sequence number, creation time, SHA-256 of the previous catalog, every complete
object with its remote message references and per-part ciphertext SHA-256, deletion
tombstones, albums (a stable random id, name, folder and member object ids), and optionally
person names with the object ids of photos they appear in. Face images and embeddings are
never included, and thumbnails aren't stored in the catalog. The reader checks the vault id,
the object count, unique ids and that every object has exactly parts 0..n-1. The three
newest generations are kept. Decompression is size-bounded. Albums and album ids are optional
fields, so the schema number is unchanged and 1.0.0 can still read newer catalogs. For
backups made before albums had ids, an id is derived from the folder and album name, so
repeated imports agree.

## Android key storage

* A non-exportable AES-256-GCM Keystore key (`ptg_wrap_v1`) seals the VMK, the database key,
  the TDLib database key and API credentials typed into the app. StrongBox is used when
  available, otherwise the platform default (usually the TEE). Settings, Security shows which.
* Each sealed file authenticates its own name, so blobs cannot be swapped.
* Sealed files and sessions live in `noBackupFilesDir`. `allowBackup="false"` and data
  extraction rules exclude everything from cloud backup and device transfer.
* This key does **not** require user authentication, so that background backup can work.

## App lock and restore authentication

Biometrics are **not** the encryption.

* **App lock** removes the UI from composition until `BiometricPrompt` succeeds. Timeouts
  use monotonic time. "Immediately" locks whenever the activity stops; "background" allows
  up to three minutes in a system screen the app itself opened.
* **Authenticate before restore and previews** requires the prompt to unlock a Keystore key
  created with `setUserAuthenticationRequired(true)`; success is proven by using that key.
  On Android 11 and later the key may allow device credentials; earlier versions require a
  strong biometric. The authorisation lasts five minutes and ends when the app locks.
* Because background backup must work without a prompt, the VMK also has a Keystore copy
  that needs no authentication. These controls therefore protect against **a person using
  your unlocked phone**, not against malicious code running inside this app's process.

## Local database

Room on SQLCipher with a random 256-bit raw key sealed by Keystore. Names, folders, dates,
face embeddings and person names are encrypted at rest. If the key is lost, the index is
recreated and the user is told; media and the remote backup are untouched.

## Telegram session

TDLib stores its database in `noBackupFilesDir`, encrypted with a random key sealed by
Keystore. The wrapper library disables TDLib's native logging. TDLib's message database is
disabled so no queue of unsent messages is kept across restarts; that behaviour belongs to
TDLib and has **not** been verified against a live account.

## Network enforcement

See "How Wi-Fi only is enforced" in [README.md](README.md). Transports that cannot be
positively identified as Wi-Fi or Ethernet (including some VPN and tethering setups) are
treated as mobile data.

## Plaintext on disk

Plaintext exists only:

* in originals the user already has;
* in decrypted copies of backups the user opened or downloaded, kept in the app's private
  **cache** directory. They expire after 24 hours and "Clear decrypted previews" removes them;
* in temporary decrypted copies made to create a thumbnail for a 1.0.0 backup, deleted as soon
  as the thumbnail is made;
* in thumbnails of backed-up items, made from the original or decrypted from the backup into a
  private app directory that Android backups leave out (at most 500 MB; kept until their
  backup is deleted);
* in a temporary location-stripped copy during export, deleted immediately afterwards;
* in files the user explicitly exports with "Restore to device".

Cache files are in app-private storage, which other apps can't read, and Android may delete
them when space runs low. Leftovers from a killed process are removed at the next start.
Flash storage and copy-on-write filesystems make guaranteed secure deletion impossible;
Android's file-based encryption protects deleted blocks at rest. Thumbnails of files on the
device are cached in memory only (the image loader's disk cache is disabled).

## Long-running Telegram work

"Load from Telegram" and the recovery scan are checkpointed in the encrypted database: the
phase, page cursor and counts, never names or secrets. A passphrase or recovery key typed for
a run is held in memory only; after the process restarts, it's asked for again. Cancelling
stops the network request in progress and deletes partial downloads. It never deletes a backup
record, and items that weren't checked keep their previous state.

## Logging

All logcat output goes through `SafeLog`, which redacts phone numbers, codes, long hex and
base64 strings, URIs, paths, media file names and `key=value` secrets, and records only the
class name of exceptions. R8 removes `Log.v/d/i` in release builds. A unit test fails if any
other production code writes to logcat or standard output. Diagnostics contain only states,
counts and error codes.

## App updates

The updater is the one place where the app installs code it downloaded, so it assumes that the
network, the download server and a swapped file are all hostile, and that only the signing key
is trusted.

* Only `https` addresses on `github.com`, `api.github.com` and `*.githubusercontent.com`, on the
  default port, without embedded credentials, are contacted; every redirect hop is checked
  against that list again, and at most five are followed. Requests are anonymous: the app has no
  GitHub account, key or cookie to send.
* The release must be a final (not draft, not pre-release) release with a plain version tag; the
  APK is the only asset that is a non-debug `.apk` of plausible size, otherwise nothing is offered.
  Nothing downloads until you tap, and the file is saved under a temporary name.
* The download must match the size in the release exactly and, when GitHub reports one, its
  SHA-256. Then `PackageManager` must read it as this app (same package name), with a higher
  version code, signed by exactly the same certificates as the installed app (compared by SHA-256).
  A file that fails any step is deleted without being handed to the installer.
* Android's installer then repeats the signature check itself and shows its own confirmation, so
  an update can never change who controls the app. A change of signing key cannot be installed
  this way.
* `REQUEST_INSTALL_PACKAGES` is the only added permission. It lets the app hand the verified file
  to the installer once you allow it in Android's *Install unknown apps* settings for this app.
* Versions 1.9.0 to 1.10.2 could store a GitHub access token, for the time the repository was
  private. Since 1.10.3 nothing reads one, and a stored one is erased when the app starts.
* An attacker who controls the GitHub account and can sign with the app's key could publish a
  malicious update; protect the signing key and the account. An attacker who controls only the
  account or the network cannot get a file installed, because they lack the signing key.

## The Windows viewer

* **Same format, second implementation.** `windows/ptg-core` re-implements the `.ptg` reader and
  writer in Rust. Every header, metadata block, chunk and trailer is authenticated before use; truncated,
  reordered and swapped parts are rejected; limits on header size, KDF cost and chunk counts
  apply before anything is allocated. It is tested against fixtures written by the Kotlin code,
  and the Kotlin tests read the same fixtures. Parts written by the Rust code are opened and
  decrypted by the Kotlin code in a test.
* **No secrets in plaintext on disk.** The Telegram session, the *api_hash* and an optionally
  remembered vault key are protected with Windows DPAPI (with an application-specific entropy
  value). Thumbnails are cached encrypted. Passphrases and recovery keys are written nowhere;
  *Keep this PC unlocked* stores the vault key they unlock. Derived keys are held in buffers that are zeroised
  when dropped; the text typed into a box passes through ordinary UI memory, as in any program.
  DPAPI protects against other accounts and copied files, not against malware running as you.
* **Optional password for the program** (from 1.11.0). A random 256-bit key encrypts (AES-256-GCM)
  the Telegram session, the *api_hash*, the remembered vault key and the file list, inside the
  DPAPI protection; that key is stored only encrypted under one derived from the password with
  Argon2id (64 MiB, 3 passes, random salt). Nothing is read or connected before the password.
  Deleting or swapping the password file leaves the saved files unreadable, and a damaged one
  keeps the program locked. *Lock now* closes the gallery but keeps the key in memory until the
  program exits. The password does not change the backup, and it doesn't protect against malware
  running as you, or someone guessing a short password on a copy of both the files and your
  Windows account.
* **Reads, and adds when asked.** The Telegram client searches the chat, downloads files and, from
  1.10.0, uploads what you choose and confirm. Every part is encrypted on the PC before it is
  sent, with its own new random data key wrapped by the vault key, and carries the same key
  slots, file name pattern and caption as the phone's parts. It writes no catalog. There are no
  calls that edit messages; the only delete call takes back parts sent for an upload that failed
  or was cancelled. Like any signed-in Telegram client, its session itself could do more, so
  protect it as you would Telegram Desktop's. *Sign out* ends this PC's session.
* **Video** is streamed from the decrypting reader into Windows' media engine through an in-memory
  stream, so decrypted video is not written to disk. The media engine and the system's codecs
  parse untrusted container data; this is the largest attack surface in the viewer, and it is
  Microsoft's code. Keep Windows updated.
* **Saved copies** are written only after every part and the SHA-256 of the original are verified;
  a failed copy is deleted.
* The Telegram connection could not be tested against a real account (see README).

## Third-party binaries

TDLib arrives as a prebuilt native library from `dev.g000sha256:tdl-coroutines-android`.
You are trusting that publisher's build. The AAR used during development had SHA-256
`ccc89420c0c803a87e807b031ac8488066ce7c12f088f4c44926aa3fd80df211`. For stronger assurance,
build TDLib from source and add Gradle dependency verification. The face model's SHA-256 is
checked before it is loaded.

## Reporting a vulnerability

This is a personal project with no security response team. Report issues privately to the
repository owner, and don't include real secrets, media or account details in reports.
