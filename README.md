# Veil

Veil is a photo gallery and an Xposed module for the Android 17 system photo picker. Folders hidden in Veil stay out of its All view and out of the picker's main Photos grid and Videos album, and pinned folders come first in both. The picker also gains folder name suggestions in its search and can find photos by what they show and the text in them.

The module hooks MediaProvider (`com.google.android.providers.media.module`) and was written against MediaProvider version 37. Every hook falls back to stock picker behaviour if it fails.

## Setup

1. Build with `nix-shell --run './gradlew assembleRelease'` and install `app/build/outputs/apk/release/app-release.apk`.
2. Enable the module for MediaProvider in Vector, or as root run `/data/adb/lspd/cli modules enable io.github.greyxp1.veil` and `/data/adb/lspd/cli scope add io.github.greyxp1.veil com.google.android.providers.media.module/0`.
3. Restart MediaProvider or reboot. Killing MediaProvider also restarts apps that have storage open.
   To open the gallery thumbnail in Veil from an unlocked Pixel Camera, also enable Veil for Pixel Camera (`com.google.android.GoogleCamera`) in Vector and restart Camera.
4. Open Veil and allow all files access, which lets it move and delete media without asking each time. As root, `appops set --uid io.github.greyxp1.veil MANAGE_EXTERNAL_STORAGE allow` does the same.

## Gallery

Veil opens on its folders, and swiping right or tapping All shows everything outside hidden folders, newest first. Pinned folders come first in pin order, then the rest by their newest item, and hidden folders sit behind the Hidden entry at the end, with pinned ones at its top and the same two pages. Opening a folder shows every photo in it and its subfolders, and swiping left lists the subfolders. Small folders list their photos under a heading instead of a tile while everything fits on the screen. Empty folders show too, except Android's standard ones, and New folder creates one in the folder you're in. Photos are sorted by capture date, falling back to the date added, and grouped by month, and dragging the scrollbar shows the month you're passing.

Long press a tile to select it, and drag on from there to select a range. While selecting, swiping sideways selects a range too. Long pressing a tile that's already selected and dragging it moves everything selected to the folder it's dropped on. While dragging, hold over a folder to open it, or at the side of the screen to switch pages or go back. Selected photos can be shared, moved to another folder or deleted. A single selected folder can be hidden, pinned or moved in the pin order, and selected folders can be deleted, which moves everything in them to the trash and removes the folders once nothing else is left in them. A folder that loses its last file to a move or the trash is removed too, though Android keeps trashed files in their folder, so it only goes once those are deleted. Deleted items stay restorable from Android's trash for 30 days. The viewer has the same actions for its photo. Edit opens photos and videos in Veil's own editors, with an option in the menu to save photos as a copy or replace the original video. The photo editor crops, rotates, flips, adjusts colours, draws and adds text, and two fingers zoom in while drawing. It keeps the photo's details and HDR, and a JPEG, PNG or WebP photo that was only rotated isn't recompressed. HEIC and AVIF photos can only be saved as JPEG copies. Swiping up shows the photo's details, where Edit metadata changes the name and date of any file, and the location, camera and description of JPEG, PNG and WebP images. Undo edit in the viewer steps back through edits to a photo or video, including replaced originals and metadata, for 30 days. Veil can also open images and videos from other apps.

Opening hidden folders, or moving photos into one, asks for a fingerprint or the screen lock. They stay unlocked until five minutes after Veil was last open, until the screen turns off, or until you choose Lock. While they're locked, their names stay out of Veil's search and folder choices, and the picker leaves them out of its device folders and folder search.

The picker applies hide and pin changes the next time it loads.

## Photo search

Veil finds photos and videos by what they show and the text in photos, in its own search and alongside the picker's stock results. Everything runs on the phone with Google's SigLIP 2 model and ML Kit's text reader. Find similar in the viewer lists photos and videos that look like the open one. Hidden folders stay out of the results.

The first time it's opened, Veil downloads the 820 MB model over Wi-Fi. Opening it while the phone charges then prepares the library, which takes about two hours for 13,000 photos and keeps going with the screen off. New photos follow soon after they're taken. Settings shows how far it is.
