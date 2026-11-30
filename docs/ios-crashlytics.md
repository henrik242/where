# iOS crash symbols (Crashlytics dSYMs)

Crashlytics needs a build's dSYM to turn addresses into function names. Releases upload it twice:
the `Upload Crashlytics dSYMs` build phase in `Where.xcodeproj` runs on every Release build, and
`fastlane ios build` uploads the dSYM gym produced. The shared Kotlin framework is static, so
Kotlin/Native frames live in the app's own dSYM; there is no separate framework dSYM.

To check what arrived: Firebase console > Crashlytics > gear icon > **dSYMs**, which lists uploaded
UUIDs and flags versions with missing symbols.

## Re-uploading a dSYM

Release CI keeps the dSYM in the `release-ipa` workflow artifact for 90 days. Open
`iosApp/Where.xcodeproj` in Xcode once first, so SPM resolves the package and `upload-symbols` exists:

```
DD=$(ls -d ~/Library/Developer/Xcode/DerivedData/Where-* | head -1)
"$DD/SourcePackages/checkouts/firebase-ios-sdk/Crashlytics/upload-symbols" \
  -gsp iosApp/Where/GoogleService-Info.plist -p ios <path to the unzipped .dSYM>
```

Dragging the `.dSYM` onto the Firebase dSYMs page does the same. Symbolication is retroactive:
crashes already collected for that build redraw with real frames a few minutes later.

## Builds without a saved dSYM

The dSYM is usually gone for good. App Store Connect only offers dSYM downloads for bitcode builds,
which Xcode dropped in 14, and `uploadSymbols: true` sends symbols to Apple without giving them back.
What still works:

- **Xcode > Window > Organizer > Crashes** shows App Store crashes symbolicated by Apple,
  independent of Crashlytics.
- **Reproduce on a local build**: running the same commit from Xcode gives a live stack and the
  exception message.
