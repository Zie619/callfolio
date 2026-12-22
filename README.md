<p align="center"><img src="docs/images/hero.jpg" alt="A sound wave turning into sheets of paper that slide into a folder"></p>

<div align="center">

<img src="docs/images/logo.svg" width="96" alt="Callfolio logo: a folder that is also a speech bubble">

# Callfolio

**Every call becomes a note, in a place you own.**

Record or import a call on your iPhone. Callfolio transcribes it on the phone, writes a proper note,<br>
and saves it to your files, Google Drive or Obsidian. Use your own AI key, or no cloud at all.

`iPhone · iOS 18+` &nbsp;·&nbsp; `SwiftUI` &nbsp;·&nbsp; `MIT` &nbsp;·&nbsp; `no account · no server · no tracking`

</div>

<p align="center">
  <img src="docs/images/calls.png" width="24%" alt="The list of calls, each with a short summary">
  <img src="docs/images/detail.png" width="24%" alt="A finished note: summary, sections and quotes with timestamps">
  <img src="docs/images/recipes.png" width="24%" alt="Recipes, the templates for notes">
  <img src="docs/images/settings.png" width="24%" alt="Settings, with the choice of AI provider">
</p>

<p align="center"><sub>The calls in these pictures are made up.</sub></p>

## What it does

1. **Gets the call in.** Record in the app, import or share an audio file, or let a [Bluetooth call recorder](#the-bluetooth-recorder) sync by itself.
2. **Transcribes it, for free, on the phone.** Whisper hears the words and a second model works out who said them. No key needed, and the audio stays on the device.
3. **Writes the note.** The model you choose reads the transcript, picks the recipe that fits (customer interview, meeting, voice note, or one you write) and fills it in: summary, quotes with timestamps, tasks with owners, and a diagram when one helps.
4. **Saves it where you want.** No export step and no lock-in.

## Save it anywhere

<img src="docs/images/anywhere.jpg" alt="Sheets of paper gliding from a folder to a notebook, a cloud and a laptop">

| Where | How | What you get |
|---|---|---|
| **On the iPhone** | Works straight away, nothing to set up | Markdown files, in the Files app |
| **iCloud Drive** | Pick a folder once | Markdown files, on all your devices |
| **Obsidian** | Pick your vault. Callfolio notices, and formats for it | Properties, callouts, tasks and a folded transcript |
| **Google Drive** | Sign in. [Your build needs a free Google ID](docs/GOOGLE_DRIVE.md) | Google Docs, or Markdown files |
| **Everything else** | Share from the note | Text or a file, to Notion, Notes, WhatsApp, mail… |

Personal calls, and calls with bank details, ID numbers or passwords, stay in the app.

## Keep it private

<img src="docs/images/private.jpg" alt="A phone with a sound wave on its screen, under a glass bell jar">

| | Transcription | Notes | Cost | What leaves the phone |
|---|---|---|---|---|
| **Private** | Whisper on the phone | Ollama or LM Studio on your computer | Free | Nothing leaves your own devices |
| **Best notes** | Whisper on the phone | Claude, OpenAI, Gemini, OpenRouter or Groq | Your provider's price | The transcript text, to that provider |
| **Fastest on long calls** | [Soniox](https://soniox.com/pricing) in the cloud | Any of the above | Soniox's price as well | The audio and the transcript |

You can switch at any time in Settings. Anything with an OpenAI-style API works too, under *Custom*. If you save to iCloud or Google Drive, the finished note goes there as well.

> [!IMPORTANT]
> Small local models get facts wrong. In our test, a 4-billion-parameter model turned "40 croissants" into "40 miles" and Tuesday into Wednesday. Use the largest model your computer can run, and check names, numbers and dates against the transcript.

- There is no Callfolio server, account, analytics or crash reporting. The app talks only to the services you choose, and to Hugging Face to download speech models.
- API keys are kept in the iPhone's Keychain. None are built into the app, and a test checks that.
- Audio stays in the app and is deleted after 30 days (you can change that). It is never saved next to your notes.
- With Soniox, the upload is deleted from their servers once the transcript is back.
- Plain `http` addresses are accepted only on your own network.

**Ask before you record.** In many places, recording a call without telling everyone on it is illegal. Knowing the rules where you and the other person are is up to you.

## Do you already pay for Claude?

Some Claude plans include monthly **API credits**, and Callfolio can run on them:

| Plan | API credits a month |
|---|---|
| Max | $100 |
| Ultra | $200 |
| Team | $20 per standard seat, $100 per premium seat, pooled up to $500 |
| Free, Pro, Enterprise | None: you pay per use |

1. Claim the credits on [claude.ai](https://claude.ai) and link them to a Claude Console organization. You need to have been on the plan for 7 days. On Team, an owner does this.
2. Create an API key in that organization at [platform.claude.com](https://platform.claude.com).
3. Paste it in Callfolio › Settings › Who writes the notes.

Unused credits do not roll over. Details and current amounts are in [Anthropic's help article](https://support.claude.com/en/articles/17154008-monthly-api-credits-for-max-ultra-and-team-plans) (checked December 2026). Callfolio never asks for your Claude login: [Anthropic does not allow that in other apps](https://code.claude.com/docs/en/legal-and-compliance), so be careful with any app that does.

## Speech models

| Model | Download | Good for |
|---|---|---|
| Small | 217 MB | Clear English, older phones |
| Large v3 Turbo | 627 MB | The best all-round choice, about 100 languages |
| Hebrew (ivrit.ai) | 900 MB | Hebrew calls |

You download one once, in Settings. Long calls take a few minutes, and Callfolio has to stay open while it works because iOS pauses apps in the background.

## Install it

You need a Mac with Xcode 26, an iPhone with iOS 18 or later, and an Apple ID.

```sh
brew install xcodegen
git clone <this repository> callfolio && cd callfolio
cp Config/Local.xcconfig.example Config/Local.xcconfig   # then put in your team id and an app id
tools/install-iphone.sh                                  # with the iPhone plugged in
```

With a free Apple ID, apps you install this way stop opening after 7 days and need installing again. A paid developer account makes that a year.

To look around first, run it in the simulator with made-up calls:

```sh
xcodegen generate && open Callfolio.xcodeproj   # add --demo under Scheme › Run › Arguments, then press Run
```

## The Bluetooth recorder

Callfolio works without any hardware. If you own a FOCASE clip-on call recorder, it can also find it, download new recordings in the background, and tidy up the device after a period you set.

| Recorder | State |
|---|---|
| `S100525` | The Bluetooth code was developed and used with a real one |
| Other families | Written and tested against a simulated recorder only. [Reports are welcome](docs/PROTOCOL.md) |

The protocol is written down in [docs/PROTOCOL.md](docs/PROTOCOL.md), so you can build your own client. `tools/fake-recorder.sh` turns a Mac into a pretend recorder, so you don't need to own one to work on it. This project is not affiliated with or endorsed by FOCASE.

## How it is built

```
Callfolio/Recorder   Bluetooth: pairing, sync, resume, and what the recorder is allowed to delete
Callfolio/Services   Pipeline → WhisperTranscriber or SonioxClient → NoteWriter → NoteBuilder → NoteFolder or GoogleDrive
                     LanguageModel is one small protocol: ClaudeClient and OpenAIStyleClient implement it
Callfolio/Views      SwiftUI screens
CallfolioTests       Unit tests, a simulated recorder, and optional live tests with real models
```

It is a native Swift app, not Expo or React Native, because it depends on background Bluetooth, Live Activities and running speech models on the phone's own chip. Run the tests with:

```sh
xcodebuild test -project Callfolio.xcodeproj -scheme Callfolio -destination 'platform=iOS Simulator,name=iPhone 17 Pro' CODE_SIGN_IDENTITY=-
```

## Help wanted

- **Android.** This would be a new Kotlin app. The [Bluetooth protocol](docs/PROTOCOL.md), prompts, recipes and note format carry over; the interface, Bluetooth code and background work do not.
- **More places to save:** Notion, Dropbox, OneDrive. `GoogleDrive.swift` is a good starting point.
- **Other recorders.** If you have a FOCASE model that isn't the `S100525`, a Bluetooth log helps a lot.
- **Recipes.** Share the ones that work for you.
- **More languages** for the app itself, which is in English today.

## Licence

[MIT](LICENSE). The projects Callfolio builds on are listed in [THIRD_PARTY.md](THIRD_PARTY.md). The illustrations were made with an image model.
