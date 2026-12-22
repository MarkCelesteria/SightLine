# SightLine for Android

SightLine is an Android camera prototype for testing player recognition and marker range. Milestone 1 includes headband and wristband detection, experimental outfit recognition, and [Field Test](docs/field-test.md) for recording performance. Multiplayer is still in development. See [the build brief](SightLine.md) for the roadmap.

## Headband and wristband test

Download the signed APK from the [latest release](https://github.com/MarkCelesteria/SightLine/releases/latest). A release build cannot update a debug installation. Uninstalling clears local app settings. Grant camera access and open Mode. Wait for the first scan time before testing. A gap longer than 600 ms between observations resets identity confirmation.

Assign each player a different color from red, orange, yellow, green, cyan, blue, purple or pink. Use vivid orange. The scanner filters out duller oranges to reduce false matches from skin and brown hair. Glare can make a real orange band harder to detect.

1. In Standard, face the camera with the headband visible. Check that the color is confirmed after two matching observations. Cover the headband and check that wrists alone cannot confirm a player.
2. In Competitive, add matching wristbands. With the headband covered, check both wrists together, then each wrist separately. Both wrists need two matching observations. One wrist needs four consecutive observations on the same side.
3. Try a mismatched wristband and then two players wearing the same color. Check that ambiguous identities stay unconfirmed.
4. In Competitive, use Field Test with No confirmation and no bands. Then run One player with an orange headband beside someone wearing no bands. Only the orange player should confirm. Repeat in shade and warm indoor light.

Keep the body in view for pose detection. Record the phone, distance, lighting, visible bands and any incorrect or missed identifications.

## Range test

1. Choose A4 for a 16 cm marker or A3 for a 25 cm marker. Share the PDF and print one page at actual size. Measure the outer black square and leave the white margin intact.
2. Mount the sheet flat, facing the camera. Grant camera access and select the matching paper size.
3. Stand 5 m away in good light. Center the square and record the ID and distance. The passing range is 4–6 m.
4. Step farther away in a clear area. Report the farthest distance where the ID stays visible, your phone model, light conditions and marker size.

## Local build

Use JDK 17 and Android SDK 37.1 with ANDROID_HOME set. On Windows run `./gradlew.bat testDebugUnitTest assembleDebug`. Find the test APK in `app/build/outputs/apk/debug`.

## Signed release

Run `./gradlew.bat -PbuildNumber=4 testDebugUnitTest assembleRelease` followed by `./Sign-Release.ps1 -BuildNumber 4`. Increase both numbers together for the next release. The script uses Android build tools 36.0.0 and the signing key under `%LOCALAPPDATA%\SightLine`. Keep a secure backup of the key and its password. The DPAPI password file depends on the Windows user profile. Keep both files out of the repository and release assets.

## Updates

Auto update starts off. When enabled, launching the app checks the latest public stable release of [MarkCelesteria/SightLine](https://github.com/MarkCelesteria/SightLine). It can download a full APK over mobile data. Android asks before installing. If Android asks you to allow installs from SightLine, return to the app and tap Install update again.

For future releases, increase the integer version code with `-PbuildNumber=N` and upload the signed universal APK as `SightLine-N.apk` with N replaced by the code. Keep the signing key private and consistent. The app checks the GitHub asset digest, package name, version code and signing certificate. Debug builds cannot upgrade to a differently signed production build.
