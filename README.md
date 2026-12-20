# Veil

Veil is an Xposed module for the Android 17 system photo picker. It hides chosen folders from the main Photos grid and the Videos album while keeping them under Device folders, puts pinned folders first in Device folders, adds folder name suggestions to picker search, and can answer typed searches with an Immich server's smart and OCR search.

It hooks MediaProvider (`com.google.android.providers.media.module`) and was written against MediaProvider version 37. Every hook falls back to stock picker behaviour if it fails.

## Setup

1. Build with `nix-shell --run './gradlew assembleRelease'` and install `app/build/outputs/apk/release/app-release.apk`.
2. Enable the module for MediaProvider in Vector, or as root run `/data/adb/lspd/cli modules enable io.github.greyxp1.veil` and `/data/adb/lspd/cli scope set io.github.greyxp1.veil com.google.android.providers.media.module/0`.
3. Restart MediaProvider or reboot. Killing MediaProvider also restarts apps that have storage open.
4. Open Veil and choose the folders to hide or pin. Changes apply the next time the picker loads.

## Immich search

Veil finds picker search text in the external libraries of an Immich account that mirror the phone's storage, and shows the matching phone files alongside the stock results. Immich assets map to phone files by the longest matching end of their path, so a library at `/var/lib/phone` holding `DCIM/Camera/IMG_1.jpg` matches `/storage/emulated/0/DCIM/Camera/IMG_1.jpg`. Hidden folders stay out of the results.

Enter the server URL, such as `https://immich.example.com`, and an API key with only the `asset.read` permission in Veil. If the server takes longer than two seconds, the picker shows only the stock results.
