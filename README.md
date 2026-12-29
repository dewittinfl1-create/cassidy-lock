# Cassidy Lock — “App Locker”

**A private, offline Android app locker.** No account, no ads, no internet
permission. You pick the apps; they stay locked until you open them with your
fingerprint, your face, or the app password you create — and they lock again
when the screen turns off.

Built by [DeWitt Digital & Creative Services](https://github.com/dewittinfl1-create).
One codebase, two editions: the public edition (package
`com.dewitt.cassidylock.public`, shown on the phone as **App Locker**) and the
personal edition (package `com.dewitt.cassidylock`, shown as **Cassidy Lock**).
The v1.3.7 release ships the personal-edition build.

## Features

- **Per-app lock methods** — each protected app can use the default method or
  its own: **Biometric (password fallback)**, **Password**, or **Two-step**
  (biometric *and* password, both required — a two-step lock never silently
  degrades to a single factor).
- **Unlock durations** — after a successful unlock, choose per app or globally
  how long it stays open: relock immediately on leaving, after 1 / 5 / 15
  minutes, or only when the screen turns off. An optional inactivity timeout
  (off / 5 / 15 / 30 minutes) re-locks the app's own settings screens.
- **Intruder selfie** — *off by default.* When you turn it on, a genuinely
  failed unlock attempt quietly snaps a front-camera photo, stored only inside
  the app's private storage (never in backups, capped and auto-pruned), and
  viewable only after you authenticate into the app.
- **Uninstall deterrent** — an optional device-admin registration with an
  *empty* policy set: it makes the app harder to remove casually, and the app
  says plainly in its own UI that this is a deterrent, not an absolute block.
- **Exclusions** — apps you mark as excluded are never locked, and your
  exclusions win over protected apps and profiles.
- **Profiles, schedules & trusted places** — group apps into profiles with
  their own methods and schedules, and mark trusted contexts (a Wi-Fi network
  or a connected Bluetooth device) where locking relaxes. Trust is off unless
  you set it up, an unknown/redacted SSID is never trusted, and trust never
  bypasses the app's own gate.
- **Notification hold-and-return** — *off by default, and best-effort* (see
  Honest limits). While an app is locked, its notifications can be held out of
  the shade and returned when you unlock. Calls, alarms, and ongoing/system
  notifications are never held. An optional **wordless placeholder** can mark
  a held notification in the shade — the app's name and the held count only,
  never any content. Returned notifications are never re-held or re-alerted,
  and opening the app clears its returned copies from the shade.
- **Encrypted backup & restore** — export your configuration to a file
  encrypted with AES-256-GCM under a backup password you choose; restore it on
  a new phone. Passwords, the recovery code, selfies, and history are never
  included in a backup.
- **Offline recovery code** — if you forget the app password, a high-entropy
  recovery code (generated in the app, stored only as a salted hash) is the
  way back in. No account, no email reset — there is no server.
- **Unlock history** — the last 100 lock/unlock events, viewable only inside
  the app.
- **Lock all now** — from the app, its watcher notification, or a Quick
  Settings tile.
- **New-app prompt** — newly installed apps can be offered for protection in a
  review queue instead of being locked silently.

## Honest limits

An app locker on stock Android works within Android's boundaries. This one
tells you where they are:

- **Recents protection is best effort.** The lock shield covers the Recents
  screen and launcher while an app is locked, but the static per-task
  thumbnail in Recents is rendered by the operating system — no non-system
  app can rewrite it, so a thumbnail captured *before* the app was locked may
  still show prior content.
- **Held notifications are re-posted by Cassidy Lock.** When a held
  notification is returned, Android requires it to be posted by the app that
  held it — the returned copy keeps the original app's title, text, icon, and
  tap action, but Cassidy Lock is the posting app, and it identifies itself
  as such. A notification whose original can't be safely retained is never
  cancelled in the first place.
- **No internet permission, offline by design.** There is nothing to phone
  home to: no analytics, no ads, no crash uploads, no account system. Crash
  reports are shown on-device, in the app, for you to read.
- Trusted Wi-Fi/Bluetooth contexts are a convenience, not a strong
  authentication factor, and the app labels them that way.

## Privacy

Everything stays on the phone: settings, hashes, history, selfies, and
backups (backups only leave the phone when *you* export the encrypted file).
The app password and recovery code are stored only as salted PBKDF2 hashes.

## Install

1. Download `cassidy-lock-v1.3.7.apk` from the
   [v1.3.7 release](../../releases/tag/v1.3.7).
2. Open it on your phone and allow the install (you may need to allow
   installs from your browser/files app for this one install).
3. Open **Cassidy Lock**, create your app password, and grant the permissions
   it walks you through (usage access and display-over-other-apps are how any
   Android app locker sees and covers other apps; camera, nearby devices, and
   notification access are only requested when you switch those specific
   features on).

Requires Android 8.0 (API 26) or newer.

## A note on signing (please read before installing)

**v1.3.7 is signed with a prototype key.** It is fully functional, but when
the production signing key ships, Android will not accept the production
build as an update to this one — switching will require a **one-time
uninstall and reinstall**. Your settings are *not* lost in that switch if you
first export an encrypted backup from inside the app (see Features) and
restore it after reinstalling. The prototype key itself is not in this
repository and never will be.

## Building

One codebase, two editions (`personal` / `public` product flavors — the
v1.3.7 release ships the personal flavor).

- **Gradle:** `./gradlew :app:assemblePublicRelease` with your own keystore:
  set `KEYSTORE_FILE`, `KEYSTORE_STORE_PASSWORD`, `KEYSTORE_KEY_PASSWORD`,
  and `KEYSTORE_KEY_ALIAS` in the environment (see `app/build.gradle`).
- **Manual:** `manual-build/build.sh <personal|public>` reproduces the
  shipping APKs by running the equivalent single-process AGP steps
  (aapt2 → javac → d8 → zipalign → apksigner) against an Android SDK
  platform/build-tools and prebuilt AGP intermediates; it reads the same
  signing values from the environment (`KEYSTORE_FILE`, `KS_PASS`,
  `KEY_PASS`, `KS_KEY_ALIAS`). It is kept as the build record for the
  original build environment, where Gradle's daemon could not run.

## Version

**v1.3.7** — package `com.dewitt.cassidylock`, versionCode 13,
minSdk 26, targetSdk 35.
