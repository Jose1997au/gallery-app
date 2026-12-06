# Night Gallery

A private phone gallery for a folder of images, GIFs and videos, with Likes, Favorites, two counters
(Finished and Assist by default), slideshows, and post info looked up on Rule34.

- `web/gallery.html` is the whole app. It runs in Chrome through the Termux helper (`web/gallery.sh`),
  and it's the page inside the Android app.
- `android/` wraps that page in an Android app: folder access, video streaming, thumbnails, app lock
  and saving backups happen natively.

## Getting the APK

Every push to `main` builds the app with GitHub Actions. The APK is attached to the newest release
(Releases > Latest > `NightGallery.apk`). Updates install over the old version and keep your data,
because every build is signed with the same key (`android/app/release.jks`). That key is why this
repo should stay private.

## First run

1. Choose the folder with your files.
2. Settings > Post info: paste the line from rule34.xxx > My Account > Options > API Access Credentials.
3. Optional: Settings > Find sources: paste a free SauceNAO API key to find where files not on Rule34 came from.

## Getting files in and out

- The + button at the top adds files from anywhere on the phone (moved by default, copied if you prefer).
- Share > Night Gallery from any app saves the file into the folder without leaving that app.
- The share button in the viewer sends a file to another app, since hidden folders don't show up in other apps' pickers.
- Deleted files go to a hidden .trash folder and can be restored from Settings > Trash.
