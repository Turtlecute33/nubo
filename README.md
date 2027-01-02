<div align="center">

<img src="docs/logo.svg" width="96" alt="Nubo logo">

# Nubo

**Open-source Filen client for Android: end-to-end encrypted cloud storage.**<br>
Your Filen drive, photos, notes and chats in a fast and private app, made for GrapheneOS. No
trackers, no Google Play Services, no native code.

[![Android 15+](https://img.shields.io/badge/Android-15%2B-3DDC84?logo=android&logoColor=white)](#build)
[![GrapheneOS](https://img.shields.io/badge/GrapheneOS-ready-2F5BC9)](#security)
[![Release](https://img.shields.io/github/v/release/Turtlecute33/nubo?include_prereleases&color=2F5BC9)](https://github.com/Turtlecute33/nubo/releases)
[![License: GPL-3.0](https://img.shields.io/badge/License-GPL--3.0-blue)](LICENSE)

<img src="docs/banner.png" width="100%" alt="Nubo for Android: the drive list, the home screen with recent files, and the file menu in dark mode">

[Download](#download) · [How it works](#how-it-works) · [Features](#features) · [Limits](#limits) ·
[Security](#security) · [Privacy](#privacy)

</div>

## Why Nubo

[Filen](https://filen.io) is an end-to-end encrypted cloud storage: your phone encrypts and decrypts
your data, and Filen gets only encrypted data. So the app on the phone holds the keys to all your
files. I made Nubo, an unofficial Filen app, to be:

- **Hardened**: new code in Kotlin with no native code, no WebView and no dynamic code loading. It
  is made to run on GrapheneOS.
- **Private**: no analytics. It connects only to the servers of Filen.
- **Fast**: many encrypted chunks at a time, over the 8 upload and 8 download hosts of Filen.
- **Small**: a 3.5 MB APK (estimate), the same for all phones.

*Nubo* is the Esperanto word for *cloud*.

## How it works

1. **Log in with your Filen account.** The phone derives the login secret from your password. Filen
   never gets the password.
2. **Browse your drive.** Filen sends encrypted names and files, and the phone decrypts them.
3. **Upload, download and share.** Transfers go on in the background, and one place shows the
   progress.
4. **Turn on what you need**: camera upload, offline files, the app lock, and tabs for Notes and
   Chats.

## Features

- **Drive**: a list or a grid, with a sort for each folder. Search, new folder, rename, move, trash
  and restore, favourites, recent files, folder colours and details.
- **Upload**: files, folders with their subfolders, and files that you share from other apps. A
  second upload of a folder skips the files that are there. Transfers wait when the network is away.
- **Photos**: a timeline of a cloud folder, and camera upload of new photos and videos, with an
  option for Wi-Fi only. Its screen shows what waits, what did not upload and why.
- **Viewers in the app**: images, video, audio, text and PDF.
- **Offline files**: they stay encrypted in Nubo. Download saves a normal copy in Download/Nubo.
- **Android file picker**: other apps can open files of your drive, read only.
- **Notes**: text, checklist, Markdown and code notes that save while you type. Pin, favourite,
  archive, trash and search.
- **Chat**: end-to-end encrypted chats with one or more Filen contacts. Reply, edit and delete
  messages, and send or accept contact requests.
- **Sharing**: public links with an expiry date and a password (Filen needs a paid plan for links),
  and read-only shares with your Filen contacts. Public Filen links open with no account.
- **Material 3 Expressive**: your wallpaper colours or the Nubo blue, light, dark and pure black.

## Limits

- No two-way folder sync, no file versions, and no upload into folders that other users share with
  you.
- Rich-text notes from the other Filen apps show as plain text, and you cannot edit them.
- Chat has no attachments and no notification of new messages.
- To make an account or to change the password, use the Filen website.

## Security

| Risk | What Nubo does |
| --- | --- |
| A stolen password | The phone derives the login secret (PBKDF2 or Argon2id, as Filen specifies). Nubo does not store your password. |
| Access to the app data | An AES-256-GCM key in the Android Keystore (StrongBox when available) encrypts the session. A key of the session encrypts the thumbnails and the file list copy. Offline files stay encrypted. Notes and chats stay in memory. |
| Plain copies of your files | Viewers decrypt into memory. "Open with", "Send a copy" and the file picker give the other app a file handle that decrypts while it reads. No decrypted file is written, except when you tap Download. |
| Another app on the phone | The file picker gives an app only the files that you pick, and has no Nubo entry while you are logged out or the app is locked. Nubo drops touches through overlays. It clears a copied link when you come back to the app. |
| Another person with your phone | App lock with fingerprint or screen lock (optional), and screenshot blocking. The lock hides the app and its preview; it does not encrypt data. Logout deletes the session, the offline files, the thumbnails, the file list copy and the queued transfers. |
| A damaged or changed file | Each 1 MiB chunk has its own authentication tag. A full download also checks the size and the BLAKE3 hash, when the uploader wrote one. |
| An attacker on the network | HTTPS only, with system CAs only: a CA that you or an admin add is not trusted. Certificate transparency on Android 16 and later. |
| A hostile note or message | Text only: Nubo never runs it as HTML, and never loads a link or an avatar from it. |
| A memory bug | No native code. Memory tagging (MTE) in sync mode on GrapheneOS and Pixel. |

## Privacy

Nubo has no ads, no analytics, no crash reports, no Google Play Services and no third-party SDKs. It
connects only to Filen, on the hosts that the official Filen SDK uses:

- `gateway.filen.io`: the API;
- `ingest.filen.io`, `ingest.filen.net`, `ingest.filen-1.net` to `ingest.filen-6.net`: uploads;
- `egest.filen.io`, `egest.filen.net`, `egest.filen-1.net` to `egest.filen-6.net`: downloads.
  Downloads and public links carry no account key.

Also:

- **What Filen can still see, with any client**: your email address, your IP address and the times
  of use, the shape of your folder tree, the file sizes, who you share with, and which items have
  links. On accounts of auth version 1 and 2, Filen also gets an unsalted hash of each lower-case
  name, so it can test guesses of common names.
- **What Nubo sends**: the user agent `nubo` on every phone, with no device ID, install ID or push
  token. It sends no "typing" or "online" signals. An open chat or chat list asks Filen for changes
  every 5 seconds; in the background Nubo asks nothing.
- **Search** runs on the phone, not on the search index of Filen, which would get hashes of parts of
  your file names.
- **On the phone**: no backups. The keyboard does not learn from passwords, codes, names, links,
  notes or messages. Notifications never show file names, do not show on a locked phone that has a
  screen lock, and do not go to a watch or a car.
- **Permissions**: photos and videos only when you turn on camera upload, and no access to their
  location, so Android removes the GPS position. No storage permission. See
  [the full list](docs/development.md#permissions).
- **Referral**: a switch on the login screen (on by default) adds the referral of the Nubo developer
  to the "Create one at filen.io" link. Filen can then give 10 GB more to your new account and to
  the developer, and it knows who invited you. A login with an existing account never sends one.
- **Links** to donations, X, Nostr and the Filen web app open in your browser.

## Download

<a href="https://fonte.turtlecute.org/add/#https://github.com/Turtlecute33/nubo"><img src="https://fonte.turtlecute.org/badge/get-it-on-fonte.svg" alt="Get Nubo on Fonte" height="80"></a>

[Fonte](https://github.com/Turtlecute33/Fonte) installs Nubo from this repository and keeps it up
to date. You can also get the APK from [Releases](https://github.com/Turtlecute33/nubo/releases).
Report problems in [Issues](https://github.com/Turtlecute33/nubo/issues).

Before you install, check the signing certificate. Its SHA-256 fingerprint is:

```text
020142d2d84c7684bcb87f6ce08190aa1b2d213236077eb464d1ff8aa615cadd
```

Compare it with the output of `apksigner verify --print-certs <file>.apk`, or use AppVerifier.
Do not install an APK with a different certificate.

## Build

Requirements: JDK 21 and the Android SDK with platform 37.2.

```sh
JAVA_HOME=/opt/homebrew/opt/openjdk@21 ./gradlew :app:assembleDebug :app:testDebugUnitTest
```

The debug build has the app ID `app.nubo.debug`. Release builds are signed with the key that
`scripts/make-release-key.sh` makes; without it, `assembleRelease` makes an unsigned APK. The
release APK is about 3.5 MB (estimate). The internals, the project layout and the tests are in
[docs/development.md](docs/development.md).

## Licence

Nubo is free software under the [GNU General Public License v3.0](LICENSE). It uses AndroidX,
Jetpack Compose and Kotlin coroutines (Apache-2.0), Bouncy Castle (MIT) for Argon2id and BLAKE3, and
Material Symbols icons (Apache-2.0).

---

<sub>Nubo is not affiliated with, or endorsed by, Filen Cloud Dienste UG. "Filen" is their
trademark. More open-source apps by Turtlecute:
<a href="https://apps.turtlecute.org">apps.turtlecute.org</a>.</sub>
