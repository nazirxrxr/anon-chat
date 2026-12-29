# PN ROOM

A simple anonymous group chat for Android. No login, no password: type a name and join the shared room.

- Messages from the last hour are shown; older ones are hidden automatically.
- Messages can be up to 50 characters.
- After you send, the Send button waits 2 seconds before it can be used again.
- Anyone with the app can read and write the same room.
- Sending and loading messages go through the app's own network code. If a send fails, the exact error (for example `HTTP 429`) is shown in the red line above the message box.

## Download

Get the latest APK from the Releases page (file `AnonChat.apk`). On the phone, allow installing from unknown sources when asked, then open the file. Version 3 installs over version 2 with the same signing key.

## Build

The APK is built by GitHub Actions (`.github/workflows/build.yml`) and attached to a GitHub Release.
The chat page lives in `app/src/main/assets/index.html` and uses the public ntfy.sh relay for messages.
The native network code is in `app/src/main/java/com/anonchat/app/MainActivity.java`.
