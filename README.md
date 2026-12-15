# Ginx

## Introduction

Ginx is a cross-device game save vault and sync application for Android phones, tablets, and handhelds.

It helps you locate game, port, and emulator save folders on your Android device, back them up securely to your private cloud vault, and restore your progress onto any device you own.

* **Vault** — Browse your backed-up saves, filter by **Emulator**, **Android**, or **PC**, inspect snapshots, and restore individual files or your entire library.
* **Find Saves** — Link save directories, scan the `Documents/Ginx` Save Hub, import `.zip` save bundles, receive shared files, or browse via compatible file explorers inside collapsible folder groups.
* **Devices & Settings** — Track synced hardware, configure your preferred file explorer (such as ZArchiver), and choose between Smart Auto-Restore or restoring directly to `Documents/Ginx`.

## Compatibility

Ginx supports Android **7.0 (API 24)** and newer across phones, tablets, and Android gaming handhelds.

Save discovery, folder linking, and direct write-back behavior can vary depending on Android version, OEM scoped-storage restrictions, and whether the target app stores saves in user-accessible folders or protected `Android/data` directories.

* **Emulator Saves:** Supports direct folder linking and auto-detection for emulators such as RetroArch, PPSSPP, Dolphin Emulator, DuckStation, DraStic DS, melonDS, My Boy! GBA, and Citra.
* **Android & Port Saves:** Recognizes games and `Android/data` save locations (such as Minecraft, Stardew Valley, Terraria, Dead Cells, Slay the Spire, Vampire Survivors, and Balatro) and classifies `Android/data` folders as **Android**.
* **PC Save Archives:** Supports organizing and backing up PC save folders and archives uploaded through the vault or Save Finder.
* **Scoped Storage Workarounds:** On non-rooted devices where Android restricts direct `Android/data` access, Ginx guides you to use the `Documents/Ginx` Save Hub or a compatible third-party explorer (like ZArchiver) to stage and transfer saves safely.

## Features

* **Unified Save Vault** — Search all backed-up games, filter by **All**, **Emulator**, **Android**, or **PC**, and view save counts, total backup size, and last-synced timestamps.
* **Collapsible Save Discovery** — Group pending local save files by folder in **Find Saves** and tap any folder header to expand or collapse its files before syncing.
* **Multiple Import & Link Flows** — Link folders with Android's Storage Access Framework, paste copied folder paths, import `.zip` save archives, or send files directly to Ginx from Android's Share sheet.
* **Verified Compression & Chunking** — Compresses save payloads with GZIP, validates integrity using SHA-256 checksums on upload and restore, and stores snapshots in chunked cloud records.
* **Smart Auto-Restore & Hub Fallback** — Automatically restores saves back to linked folders when writable, or routes restores into `Documents/Ginx` (including staged export when needed) so progress is never trapped by permissions.
* **Google Sign-In & Multi-Device Tracking** — Sign in with your Google account using Credential Manager (with compatibility fallbacks for Android 13 and older builds) and view or remove linked devices in the **Devices** tab.
* **Third-Party File Explorer Integration** — Set a default explorer in **Settings** (including ZArchiver, Solid Explorer, Material Files, Cx File Explorer, MiXplorer, Total Commander, and others) for easier `Android/data` workflows.

## Data Storage & Architecture

Ginx isolates user data both locally on-device and in Cloud Firestore:

* **Cloud Firestore (`/users/{userId}`)** — Stores each signed-in user's data privately under zero-trust security rules across `devices`, `games`, `saves`, and chunked `chunks` subcollections.
* **Local Preferences (`DataStore`)** — Persists linked folder URIs, explorer preferences, restore mode settings, and device registration identifiers on the device.
* **Save Hub (`Documents/Ginx`)** — Acts as a shared user-visible staging directory on internal storage for importing, inspecting, and restoring save files.

## Technology

* [Kotlin](https://kotlinlang.org/) & [Jetpack Compose](https://developer.android.com/compose) — Material Design 3 UI, Navigation Compose, ViewModel, `StateFlow`, and Kotlin Coroutines/Flow.
* [Firebase Authentication](https://firebase.google.com/docs/auth) & [Cloud Firestore](https://firebase.google.com/docs/firestore) — Private per-user authentication and chunked save storage.
* [Jetpack Credential Manager](https://developer.android.com/identity/sign-in/credential-manager) & Google Play Services Auth — Cross-version Google Sign-In support.
* [Android Storage Access Framework (SAF)](https://developer.android.com/guide/topics/providers/document-provider), MediaStore, and `FileProvider` — Scoped folder access, `Documents/Ginx` hub sync, and `.zip` / file sharing.
* [Jetpack DataStore](https://developer.android.com/topic/libraries/architecture/datastore) — Local user settings and linked folder persistence.

## Getting Started

1. Install and open **Ginx** on your Android phone, tablet, or handheld (Android 7.0+).
2. Sign in with your **Google account** to initialize your private cloud vault and register your device.
3. Open **Find Saves** to scan `Documents/Ginx`, link an emulator or game save folder, import a `.zip` archive, or share save files from a compatible explorer such as ZArchiver.
4. Upload your discovered save folders to the **Vault** and assign them to **Emulator**, **Android**, or **PC**.
5. On another device, sign in with the same Google account and use **Restore All Data** or select a game in the **Vault** to restore its saves.

## Project Status

Ginx is currently at version `0.0.1` and is actively developed. Features covering `Android/data` folder discovery, explorer workflows, multi-device tracking, and cloud vault organization continue to be refined.

## Bugs and Issues

If you run into sign-in errors, folder permission issues, duplicate files, or restore failures, please include as much context as possible when reporting an issue:

* Device model, manufacturer, and Android version.
* Ginx app version (`0.0.1` or newer).
* Target game, port, or emulator name and save folder location (e.g., internal storage vs. `Android/data`).
* File explorer used (if applicable, e.g., ZArchiver or system file picker).
* Steps to reproduce the issue.

## Contributing

Contributions, bug reports, and verified save-path mappings for additional emulators and games are welcome. Please verify any path hints or compatibility notes on real hardware before submitting changes.

## Note

Ginx is a utility designed to help users back up and transfer their own game save files across devices.

It is not affiliated with or endorsed by any game publisher, emulator developer, or file manager listed in the app. Users are responsible for complying with applicable laws, software licenses, and terms of service for the games and emulators they use.

---

**Back up your saves. Switch devices seamlessly. Never lose your progress.**
