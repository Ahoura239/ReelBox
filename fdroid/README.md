# F-Droid build

Use the `fdroid` branch for org.reelbox.app. The website version is on `main`.
This branch keeps LibVLC for Android playback. It leaves out Google Cast,
launch reporting and the remote banner feed. Catalogue,
artwork and video still use the ReelBox service and external media hosts.

## Updates

Open **More → About Reelbox → Check for updates**. An install signed with
the website key can check the ReelBox feed and download a newer APK after you
approve it. The app warns that this bypasses F-Droid's checks. Android asks
before installing. Builds signed with any other key offer to open F-Droid
instead. There are no checks on launch.

## Build

Use Flutter 3.47.9 (commit `c197ca5199e9ee5661e865596c9c07294dfab51c`),
OpenJDK 17, Android SDK 36 and NDK 28.2.13676358.

```sh
flutter pub get --enforce-lockfile
flutter build apk --release --no-pub --target-platform=android-arm64
python3 fdroid/verify_apk.py phone build/app/outputs/flutter-apk/app-release.apk
```

The APK is unsigned; F-Droid signs its own builds. The build does not need an API
key or the website signing key. A differently signed APK cannot update a
website installation in place.

## Review

- Use [org.reelbox.app.yml](org.reelbox.app.yml) as the draft `fdroiddata` recipe.
- Review `TetheredNet` and `NonFreeNet`: the catalogue has a fixed endpoint
  and points to third-party media hosts. Some media sources still use HTTP.
- Ask reviewers to confirm whether the pinned Maven Central LibVLC AAR can be reused
  or must be built from the upstream source pins.
- [LibVLC source and license notices](../third_party/libvlc/README.md).
