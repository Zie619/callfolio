# Working on Callfolio

Bug reports, recipes, translations and code are all welcome. For anything bigger than a fix, open an issue first, so nobody does work that can't go in.

Two rules that have no exceptions:

- **No keys, real recordings or real transcripts** in code, tests, pictures or issues. The people in the demo calls don't exist.
- **Calls are private.** Nothing may leave the phone except to a service the user picked. No analytics, no crash reporting, no server of ours.

## Look around with made-up calls

**Android,** with a phone or emulator connected (JDK 21 and the Android SDK; the emulator has to be an ARM one, as on a Mac with Apple silicon):

```sh
cd android
./gradlew installDebug
adb shell am start -n app.callfolio.debug/app.callfolio.MainActivity --ez demo true
```

**iPhone,** in the simulator (Xcode 26 and `brew install xcodegen`):

```sh
cd ios
xcodegen generate && open Callfolio.xcodeproj   # add --demo under Scheme › Run › Arguments, then press Run
```

## Run the tests

```sh
cd android && ./gradlew testDebugUnitTest lintDebug
```

```sh
cd ios && xcodebuild test -project Callfolio.xcodeproj -scheme Callfolio -destination 'platform=iOS Simulator,name=iPhone 17 Pro' CODE_SIGN_IDENTITY=-
```

They need no keys: the cloud services are stand-ins, and so is the recorder. `LiveModelTests` and `LiveWhisperTests` in the iPhone app use a real model when you point them at one. How is written at the top of each.

GitHub runs the same tests on every pull request, builds the Android release version, and looks for keys that got in by accident.

## Where things are

| | iPhone: `ios/Callfolio/` | Android: `android/app/src/main/java/app/callfolio/` |
|---|---|---|
| From recording to saved note, step by step | `Services/Pipeline.swift` | `core/Pipeline.kt` |
| Speech to text on the phone | `Services/WhisperTranscriber.swift`, `WhisperModel.swift` | `phone/Transcriber.kt`, `core/Speech.kt`, `core/SpeechModel.kt` |
| Speech to text in the cloud | `Services/SonioxClient.swift` | `core/SonioxClient.kt` |
| The prompts | `Services/NoteWriter.swift` | `core/NoteWriter.kt` |
| Talking to Claude and to everyone else | `Services/ClaudeClient.swift`, `OpenAIStyleClient.swift` | `core/ClaudeClient.kt`, `core/OpenAIStyleClient.kt` |
| What a note looks like | `Services/NoteBuilder.swift` | `core/NoteBuilder.kt` |
| Where notes go | `Services/NoteFolder.swift`, `GoogleDrive.swift` | `phone/NoteFolder.kt`, `phone/GoogleDrive.kt`, `core/DriveApi.kt` |
| Built-in recipes | `Models/Recipe.swift` | `core/Recipe.kt` |
| The Bluetooth recorder | `Recorder/` | `recorder/` |
| Screens | `Views/` | `ui/` |

On Android, `core/` knows nothing about Android, so all of it can be tested without a phone. `phone/` is the part that does.

The prompts, recipes and note format are meant to be the same in both apps. If you change one, please change the other, or say so in the pull request.

## Add an AI provider

If it has an OpenAI-style API, it is one more line in the `Provider` list (`LanguageModel.swift` and `Provider.kt`): a name, an address and the page where people get a key. Anything else implements `LanguageModel`, which has a single function: a system prompt, a user prompt and a JSON schema in, text out.

## Add a place to save

Start from `GoogleDrive.swift` and `DriveApi.kt`. Whatever you add has to:

- replace the note when a call is summarized again, and never overwrite anyone else's file or one the user has edited
- ask for the smallest permission the service offers
- keep its sign-in on the phone

## Make a release

1. Raise the version in `android/app/build.gradle.kts` (`versionCode` and `versionName`) and in `ios/project.yml` (`MARKETING_VERSION` and `CURRENT_PROJECT_VERSION`). Keep the two the same.
2. **Android:** put the signing key in `android/keystore.properties`, which Git ignores: `storeFile`, `storePassword`, `keyAlias` and `keyPassword`. It has to be the same key every time, or phones refuse the update. Then run `./gradlew assembleRelease`.
3. **iPhone:** run `REPO=<owner>/callfolio ios/tools/build-ipa.sh`. It makes `ios/build/Callfolio.ipa` without a signature and updates `altstore.json`, which SideStore and AltStore read. Commit that file.
4. Make a GitHub release with the tag `v` and the version, for example `v0.3.0`, and attach the two files as `Callfolio.apk` and `Callfolio.ipa`. The download links in the README and in `altstore.json` depend on those names.
