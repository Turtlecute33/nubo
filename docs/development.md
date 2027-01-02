# Development

The design is in [DESIGN.md](DESIGN.md). The protocol research is in
[research/protocol.md](research/protocol.md), [research/notes.md](research/notes.md) and
[research/chat.md](research/chat.md).

## How it works inside

- **Login**: `/v3/auth/info` gives the salt and the auth version. The app derives the login secret
  and the key that opens the account keys, logs in with the secret, then reads the master keys (or
  the data key on v3 accounts) and the RSA key pair.
- **Metadata**: names and file keys are encrypted with AES-256-GCM in the Filen formats `002` and
  `003`; old `U2FsdGVk` data is read only.
- **Files**: each 1 MiB chunk is AES-256-GCM with a random nonce. Uploads hash each encrypted chunk
  (SHA-512) for the server, and the plain file (BLAKE3) for the metadata.
- **Shares and links**: a folder share or link holds a copy of the metadata of each item inside,
  encrypted for the receiver (RSA-OAEP-SHA512) or with the link key. Each new, moved or renamed
  item is added there too. The key of a public link is in the part of the URL after `#`, which no
  browser sends to a server.
- **Writes** take the same "drive-write" lock as the official apps, so they do not race with
  Filen's desktop sync. Note writes take their "notes-write" lock.
- **Notes and chats**: each note and each chat has its own key. Each participant gets a copy of
  that key, encrypted with their RSA public key (RSA-OAEP-SHA512). Titles, note content and messages
  are encrypted with it in the Filen `002` format.
- **Background work**: transfers that you start run as a user-initiated data transfer job, with a
  notification. Camera upload is a job that runs when new media come; a boot receiver schedules it
  again after a reboot.

## Permissions

| Permission | Why |
|---|---|
| Internet, network state | The Filen hosts (see [Privacy](../README.md#privacy)); transfer jobs wait for a network. |
| Notifications | Transfer progress (asked at the first transfer) and camera upload problems. |
| Run user-initiated jobs | Transfers go on when you leave the app. |
| Photos and videos | Camera upload only, asked when you turn it on. |
| Receive boot completed | Camera upload starts again after a reboot. |
| Biometric | The optional app lock. |
| Hide overlay windows | Other apps cannot draw over Nubo. |

No storage permission: uploads use the system file and photo pickers, and downloads go to
`Download/Nubo` through MediaStore.

## Project layout

- `app/src/main/kotlin/app/nubo/crypto`: key derivation and the Filen encryption formats.
- `app/src/main/kotlin/app/nubo/api`, `net`: the API envelope, login, and HTTPS through the
  platform HttpEngine (Cronet).
- `app/src/main/kotlin/app/nubo/drive`: listings, writes, sharing, links, upload and download.
- `app/src/main/kotlin/app/nubo/notes`, `chat`: notes, chats and contacts.
- `app/src/main/kotlin/app/nubo/transfer`, `work`: the transfer queue, camera upload and
  notifications.
- `app/src/main/kotlin/app/nubo/media`, `offline`: thumbnails, streamed reads, "Open with" and
  offline files.
- `app/src/main/kotlin/app/nubo/data`: the Keystore vault, the session and the settings.
- `app/src/main/kotlin/app/nubo/ui`: theme, shared components, navigation and screens.

## Validation

Run the JVM tests, lint and the two builds:

```sh
./gradlew :app:testDebugUnitTest :app:lintDebug :app:assembleDebug :app:assembleRelease
```

The tests (106) cover the crypto against the known-answer values of the Filen SDK, the v2 login with
two-factor codes against a scripted server, the download order, size and hash checks, the download
window, the host of each chunk, a lost network, the progress of a batch, the chunk count, name rules, item decoding, sort order, the settings
file, link URLs and link passwords, the retry rule, the error texts, camera upload errors, search,
the viewer cache, the note and chat encryption, the checklist format, note previews, the unread rule
of chats, the camera upload status file and the document IDs of the file picker.

On a Pixel 9 Pro XL with GrapheneOS and a test account with synthetic files, these steps were
tested: login, upload (empty, exactly 1 MiB and larger files), a download with the same SHA-256
as the source, a share of three files from another app, new folder, rename, trash, undo and
restore, search, offline files, and all viewers. The results are in
[research/device-test.md](research/device-test.md). The reviews of the code are in
[review/](review/); the newest one tells what was tested on an emulator.
