# Telegram Auto Backup (Android)

Native Android starter project. Target behavior:
- Scan images and videos from shared MediaStore collections (all Gallery folders).
- Queue new media and upload to the user's Telegram Saved Messages.
- Run background work with retry and deduplication.

## Current status

This repository is a **starter foundation**, not a finished backup app.
It currently contains:
- Android Gradle project setup
- Basic Compose screen
- Runtime permission request for Gallery media
- MediaStore scanner for image and video collections

It does **not** yet upload to Telegram. Telegram user-account login and sending to Saved Messages require TDLib integration, native Android TDLib binaries, secure local authorization storage, and an upload queue. Do not put Telegram session strings, API hashes, or other secrets in source code or GitHub.

## Build

Open the repository in Android Studio, or use GitHub Actions to build the APK. A Gradle wrapper should be added/generated before CI builds.

## Planned modules

1. TDLib client and authorization flow
2. Room database for upload queue and deduplication
3. WorkManager scheduling and foreground upload notification
4. Settings: Wi-Fi only / Wi-Fi + mobile data, pause/resume, scan status
5. HyperOS battery/background guidance
