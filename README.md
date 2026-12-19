# Veil

Veil is an Xposed module for the Android 17 system photo picker. It hides chosen folders from the main Photos grid and the Videos album while keeping them under Device folders, puts pinned folders first in Device folders, and adds folder name suggestions to picker search.

It hooks MediaProvider (`com.google.android.providers.media.module`) and was written against MediaProvider version 37. Every hook falls back to stock picker behaviour if it fails.

## Setup

1. Build with `nix-shell --run './gradlew assembleRelease'` and install `app/build/outputs/apk/release/app-release.apk`.
2. Enable the module for MediaProvider in Vector, or as root run `/data/adb/lspd/cli modules enable io.github.greyxp1.veil` and `/data/adb/lspd/cli scope set io.github.greyxp1.veil com.google.android.providers.media.module/0`.
3. Restart MediaProvider or reboot. Killing MediaProvider also restarts apps that have storage open.
4. Open Veil and choose the folders to hide or pin. Changes apply the next time the picker loads.
