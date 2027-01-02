# Full review 2027-01-02

A review of the full app at 0.5.2 (core, main screens, notes, chat and viewers), a check of the official Filen app and
SDKs, and the library updates. It starts from issue 1. The IDs go on from
[full-review-2026-11-19.md](full-review-2026-11-19.md). All fixes are in 0.6.0.

Format: `ID [severity] [status]` with PROBLEM, FIX and VERIFY. "Emulator" is the test at the end.

A second review read only the changes. It found no high finding and 16 gaps in them (for example a chat message that could
go out two times after a rotation, and the old mark file of an updated app in R-106). They are fixed in the same release.

## Data loss and sessions

- R-104 [high] [fixed] (issue 1)
  PROBLEM: "Share with Filen users" logged the user out and deleted the offline files. Filen answers
  `api_key_not_found` for a receiver that it refuses, and Nubo read that as the end of the session. The check "No Filen
  account has this email" could not work: Filen gives a made-up key for an unknown address.
  FIX: a logout only after a second call shows that the key itself is refused (`Api.keyRefused`). Shares go to
  contacts, as in the official apps: the sheet lists them, and sends and answers contact requests.
  VERIFY: `ApiTest`; live calls with the test account (F-78). Not tested: a share between two real accounts.
- R-106 [high] [fixed]
  PROBLEM: with camera upload turned off and on again, "All photos on this phone" uploaded only the photos since the
  last upload. The screen showed nothing that waits. "Include videos", turned on later, skipped the older videos.
  FIX: the switch starts with an empty mark; photos and videos have their own mark.
  VERIFY: emulator.
- R-111 [high] [fixed]
  PROBLEM: the text of a note was only in the screen. A failed save and then Back, a rotation or the app lock lost it.
  Text typed during a conflict or a type change was lost too.
  FIX: `NoteEditors` keeps an editor until the server has its text. The field is read only while its text changes.
  VERIFY: emulator (offline, rotation, Back, open again, online).
- R-112 [high] [fixed]
  PROBLEM: the official apps change the type of a note and keep its content. Such a "checklist" showed as one empty row,
  and the first edit or type change erased the text.
  FIX: content with no list becomes one row for each line. VERIFY: `NotesTest`.
- R-117 [medium] [fixed] A move, trash, restore or delete of many items that failed in the middle left the old lists, and
  the moved items did not get to the shares. A second restore stopped at the first restored item.
- R-119 [medium] [fixed] An upload failed after all its data was sent when another client held the write lock for 30 s.
  It now waits up to 3 min.
- R-120 [medium] [fixed] A folder link that failed in the middle stayed, with missing files. It is removed now.
- R-122 [medium] [fixed] "Try again" for a camera item, and two picked files with one name, could replace another file.
- R-123 [medium] [fixed] The text of a chat was lost with the screen; an edit could go out as a new message.

## Security and privacy

- R-107 [medium] [fixed]
  PROBLEM: new note and chat keys were encrypted with the public key that the server gave at login. A bad server could
  give its own key and read them.
  FIX: the public key comes from the private key. VERIFY: `CryptoTest` with the known key pairs.
- R-105 [high] [fixed before release]
  PROBLEM: the new secure text field of Compose 1.13 gives the plain password to accessibility services; the old field
  gave dots. Found while the old, deprecated field was replaced.
  FIX: `PasswordField` gives dots. VERIFY: a `uiautomator` dump with made-up text.
- R-124 [medium] [fixed] A hostile note of 100,000 "<" blocked the main thread for seconds (quadratic patterns).
  VERIFY: `NotesTest`.
- R-125 [low] [fixed] The search text of notes went into the saved state.
- R-126 [low] [fixed] An old share or link came back when the app started from the recents screen.

## Transfers and camera upload

- R-109 [medium] [fixed] A network loss of a few seconds failed each file of the queue. A file now waits for a network
  below the VPN, because a VPN stays when Wi-Fi goes away. VERIFY: `OnlineTest`; emulator, with no VPN.
- R-110 [medium] [fixed] The transfer job ended while a folder was read, and the system could then freeze the app.
- R-116 [medium] [fixed] A folder upload stopped at the first folder that Filen refuses ("R.E.M."). VERIFY: emulator.
- R-108 [medium] [fixed] After a restart or a change of a setting, photos that waited stayed until the next new photo.
- R-113 [medium] [fixed] (0.5.2) Viewers and thumbnails waited behind up to 32 transfer chunks. VERIFY: `ApiTest`.
- R-114 [medium] [fixed] (0.5.2) On a network that blocks the extra Filen domains, 7 of 8 chunks waited 60 s.
  VERIFY: `ApiTest`.
- R-118 [medium] [fixed] Photos from the photo picker got the upload time as their date.
- R-127 [low] [fixed] The progress of many files stayed near 0 %. VERIFY: `SummaryTest`.
- R-128 [low] [fixed] Small uploads waited for each other in the share check; large queues copied the list for each file;
  the camera mark was written two times for each photo.
- R-129 [low] [fixed] A photo with a date in the future stopped camera upload. A lost answer for the write lock kept it
  for up to 60 s. A drive with more than 200,000 items was downloaded 3 times before the error.

## Viewers, chat and screens

- R-115 [high] [fixed] A zoomed image disappeared when the last finger went up (a NaN offset). VERIFY: emulator.
- R-121 [medium] [fixed] With Nubo as the app for Filen links, "Password and two-factor" and all other pages of
  app.filen.io opened Nubo and did nothing. VERIFY: emulator, 9 URL forms.
- R-130 [medium] [fixed] The screen went off during a video. Paused media started again after a rotation.
- R-131 [medium] [fixed] New chat messages came below the visible area; after a long time away, messages were missing;
  messages were marked as read behind an error.
- R-132 [medium] [fixed] "Start chat" could close the app when the user went back meanwhile.
- R-133 [medium] [fixed] Search results, Recents, Favourites and Offline showed the old name or folder after a change.
- R-134 [medium] [fixed] An open folder read its list again for each uploaded file, and no read came to its end.
- R-135 [medium] [fixed] The name dialog closed before it told that Filen refuses the name.
- R-136 [low] [fixed] Messages were lost while the app was locked, and an ended session gave no reason (R-85 is done).
- R-137 [low] [fixed] Smaller faults: a selection lost by "Cancel", pull to refresh with no error or on empty screens, two
  searches that shared one text, side insets in landscape, the order and the texts of Transfers, labels for screen
  readers, a PDF that stayed open, late first messages in a chat.
- R-138 [low] [fixed] Dead code: 21 icons, unused parameters, settings and a notification channel.

## Open

- R-52 [partly], R-72 [open], R-101 [partly]: no change.
- R-139 [low] [open] Open dialogs, sheets and the folder picker close on a rotation.
- R-140 [low] [open] Three images near the 80 MB limit, one next to the other, can use much memory at the same time.
- R-141 [low] [open] `filen-rs` sends a call again after an unclear error only for a list of safe calls. Nubo also does
  it for `item/share`, restore, "empty trash" and link writes. No harm is known: a second call has the same result.

## Official apps, checked 2027-01-02

- No change since 2026-11-19 breaks a client (`filen-rs`, `filen-ts`, `filen-sdk-ts`, `filen-sdk-go`).
- New in Nubo from the official app: folder colours, details with the size of a folder, "Show in folder", favourites for
  a selection, download from the trash, shares through contacts.
- Not taken, small: an unread count for chats, duplicate and export of a note, a new text file, album choice for camera
  upload, "Allow download" for links. Not taken, large: editing text files, folders that stay offline, document scan.
- Non-goals of DESIGN §3 stay: file versions, note tags and history, chat attachments.

## Emulator test

2027-01-02, Android 17 emulator, debug build, the Filen test account, made-up files: login; the name rules; details and
colour; the share sheet with no contacts; a folder upload with a refused subfolder (8 of 8 other files); an upload and a
download of 42 MB with the network off for some seconds (the same SHA-256); search, rename and "Show in folder"; zoom;
the note of R-111; camera upload with new, old and offline photos; the selection bar; landscape.

Not tested: a share or a chat between two accounts, real camera photos and videos, a phone.
