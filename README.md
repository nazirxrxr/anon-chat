# Anon Chat

A simple anonymous group chat for Android. No login, no password: type a name and join the shared room.

- Messages from the last hour are shown; older ones are hidden automatically.
- Messages can be up to 1000 characters.
- Anyone with the app can read and write the same room.

## Download

Get the latest APK from the Releases page (file `AnonChat.apk`). On the phone, allow installing from unknown sources when asked, then open the file.

## Build

The APK is built by GitHub Actions (`.github/workflows/build.yml`) and attached to a GitHub Release.
The chat page lives in `app/src/main/assets/index.html` and uses the public ntfy.sh relay for messages.
