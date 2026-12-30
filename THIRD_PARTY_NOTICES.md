# Third-party notices

The in-app notices (About, Open-source licenses) are in `app/src/main/assets/licenses.txt`.
This is a summary, not legal advice. Check each project's current licence before
distributing the app.

## Face embedding model

| | |
|---|---|
| File | `app/src/main/assets/mobilefacenet.tflite` (5,233,396 bytes) |
| SHA-256 | `d8ba40c0127fb8ca9917e8fddc79bbbda063657bc92a496d34da0bc8a760443b` (checked at load) |
| Obtained from | `github.com/syaringan357/Android-MobileFaceNet-MTCNN-FaceAntiSpoofing`, `app/src/main/assets/MobileFaceNet.tflite`, commit `ca554ba58eaeb700dd536a4ff08bf2af4c107e45` (2019-10-30) |
| Repository licence | MIT, Copyright (c) 2019 syaringan357 |
| Upstream implementation | `github.com/sirius-ai/MobileFaceNet_TF`, Apache License 2.0, which the source repository's README references |
| Architecture | MobileFaceNets (Chen et al., arXiv:1804.07573) |
| Input and output | `float32 [2,112,112,3]`, RGB, `(x - 127.5) / 128`, to `float32 [2,192]`, L2-normalised by the app. Shapes verified by reading the file |

### Provenance caveats (please read before distributing)

* The repository that distributes this file does not state exactly how it was converted or
  which data it was trained on. The link to the sirius-ai implementation is by reference
  only; it has not been proven that this file was converted from that project's weights.
* The sirius-ai README directs training to datasets such as **MS-Celeb-1M-derived "MS1M"**
  and **VGGFace2**. These are web-collected face datasets with research-oriented terms.
  To our knowledge MS-Celeb-1M was withdrawn by Microsoft in 2019 amid consent concerns.
  This was not independently re-verified here.
* An MIT or Apache licence on code and a model file **does not by itself clear the rights
  in, or the ethics of, the training data.** Get legal and privacy review before
  distributing, or replace the model with one whose training data you can account for.

To replace it: add the new file to assets, create a new `FaceModelSpec` (new `id`, hash,
sizes), adjust preprocessing in `LiteRtFaceEmbedder`, and re-choose the similarity
threshold. A new `id` automatically re-analyses media. Old embeddings are never compared
with new ones.

### Accuracy limitations

No accuracy benchmark was run for this app. The upstream project reports about 99.4% on the
LFW verification benchmark for **its own** model; that figure should not be assumed for this
file or for personal photo libraries. Expect false matches and misses, particularly for
children, family members who look alike, large age differences, side views, poor light,
occlusion and small faces. Error rates of face recognition systems are known to differ across
demographic groups.

The default "same person" threshold is cosine similarity **0.60**, derived from the upstream
sample's rule (squared L2 distance of unit vectors below 0.8). It has not been re-calibrated.

## Libraries

| Component | Version | Licence |
|---|---|---|
| AndroidX, Jetpack Compose, Material 3, Room, WorkManager, DataStore, Biometric, Media3, ExifInterface | see `gradle/libs.versions.toml` | Apache-2.0 |
| Kotlin, kotlinx.coroutines, kotlinx.serialization | 2.3.21, 1.11.0, 1.11.0 | Apache-2.0 |
| Dagger, Hilt | 2.58 | Apache-2.0 |
| Coil | 2.7.0 | Apache-2.0 |
| LiteRT | 1.4.2 | Apache-2.0 |
| libphonenumber | 9.0.44 | Apache-2.0 |
| tdl-coroutines-android (g000sha256) | 18.0.0 | Apache-2.0 |
| TDLib (inside the above) | 1.8.70, commit `23383aef218a3123f02b744bfa91bde21056a814` | Boost Software License 1.0; links OpenSSL and zlib |
| SQLCipher for Android | 4.20.0 | BSD-style (Zetetic); includes SQLite (public domain) |
| Bouncy Castle `bcprov-jdk18on` | 1.87 | Bouncy Castle Licence (MIT-style) |
| Google ML Kit Face Detection (bundled model) | 16.1.7 | **Proprietary**, under the ML Kit Terms of Service. Not open source |

Test-only: JUnit 4 (EPL-1.0), Robolectric (MIT), Turbine (Apache-2.0), AndroidX Test
(Apache-2.0).

## Windows viewer (Rust)

The Windows viewer in `windows/` is built from Rust crates, all open source and linked into the
single executable (259 crates in total; the full list is in `windows/Cargo.lock`). Licences
found among them: MIT, Apache-2.0, "MIT OR Apache-2.0" (most), Zlib, BSD-2/3-Clause, ISC,
0BSD, BSL-1.0, Unlicense, Unicode-3.0 and, for the bundled fonts, OFL-1.1 and the Ubuntu
Font Licence. One crate (`self_cell`) is "Apache-2.0 OR GPL-2.0-only"; it is used under
Apache-2.0. There is no copyleft code in the program.

| Crate | Version | Licence |
|---|---|---|
| egui / eframe | 0.38 | MIT OR Apache-2.0 (default fonts: OFL-1.1, Ubuntu Font Licence) |
| grammers (client, session, mtproto, mtsender, crypto, tl-types) | 0.12 | MIT OR Apache-2.0 |
| RustCrypto: aes-gcm, argon2, hkdf, hmac, sha2 | see `windows/Cargo.lock` | MIT OR Apache-2.0 |
| image | 0.25 | MIT OR Apache-2.0 |
| rfd | 0.18 | MIT |
| arboard, clipboard-win (copy and paste) | 3.7 / 5.5 | MIT OR Apache-2.0 / BSL-1.0 |
| tokio | 1 | MIT |
| windows, windows-core | 0.101 | MIT OR Apache-2.0 |
| serde, serde_json, thiserror, zeroize, log | 1 / 2 | MIT OR Apache-2.0 |

Video playback uses the Media Foundation media engine and codecs that come with Windows; no
codec is bundled. The Telegram protocol library does not use Telegram's TDLib.

## Telegram

"Telegram" is a trademark of its owner. This app is not affiliated with or endorsed by
Telegram. Using the Telegram API requires agreeing to Telegram's API Terms of Service.
The app's icons and interface are original and don't use Telegram or Google branding.
