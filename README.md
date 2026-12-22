<p align="center"><img src="docs/images/hero.jpg" alt="A sound wave turning into sheets of paper that slide into a folder"></p>

<div align="center">

<img src="docs/images/logo.svg" width="96" alt="Callfolio logo: a folder that is also a speech bubble">

# Callfolio

**Every call becomes a note, in a place you own.**

Record or import a call on your phone. Callfolio transcribes it right there, writes a proper note,<br>
and saves it to your files, Google Drive or Obsidian. Use your own AI key, or no cloud at all.

`iPhone` &nbsp;·&nbsp; `Android` &nbsp;·&nbsp; `MIT` &nbsp;·&nbsp; `no account · no server · no tracking`

**[Download for Android](../../releases/latest/download/Callfolio.apk)** &nbsp;·&nbsp; **[Get it on iPhone](#iphone)** &nbsp;·&nbsp; [Privacy](PRIVACY.md) &nbsp;·&nbsp; [Contribute](CONTRIBUTING.md)

</div>

<p align="center">
  <img src="docs/images/iphone-calls.png" width="24%" alt="iPhone: the list of calls, each with a short summary">
  <img src="docs/images/iphone-detail.png" width="24%" alt="iPhone: a finished note with a summary, sections and quotes with timestamps">
  <img src="docs/images/android-transcript.png" width="24%" alt="Android: the transcript, with the name of each speaker">
  <img src="docs/images/android-calls.png" width="24%" alt="Android: the list of calls, with buttons to record and import">
</p>

<p align="center"><sub>Left: iPhone. Right: Android. The calls in these pictures are made up.</sub></p>

## What it does

1. **Gets the call in.** Record in the app, or import or share an audio file. On Android, it can pick up [the calls your phone records itself](#calls-your-android-phone-records-itself). A [Bluetooth call recorder](#the-bluetooth-recorder) syncs by itself.
2. **Transcribes it, for free, on the phone.** Whisper hears the words and a second model works out who said them. No key needed, and the audio stays on the device.
3. **Writes the note.** The model you choose reads the transcript, picks the recipe that fits (customer interview, meeting, voice note, or one you write) and fills it in: summary, quotes with timestamps, tasks with owners, and a diagram when one helps.
4. **Saves it where you want.** No export step and no lock-in.

## Save it anywhere

<img src="docs/images/anywhere.jpg" alt="Sheets of paper gliding from a folder to a notebook, a cloud and a laptop">

| Where | How | What you get |
|---|---|---|
| **On the phone** | Works straight away, nothing to set up | Markdown files, in the Files app or in Documents |
| **iCloud Drive** (iPhone), or any folder | Pick a folder once | Markdown files, wherever that folder syncs to |
| **Obsidian** | Pick your vault. Callfolio notices, and formats for it | Properties, callouts, tasks and a folded transcript |
| **Google Drive** | Sign in. [Needs your own build with a free Google ID](docs/GOOGLE_DRIVE.md) | Google Docs, or Markdown files |
| **Everything else** | Share from the note | Text or a file, to Notion, Notes, WhatsApp, mail… |

Personal calls, and calls with bank details, ID numbers or passwords, stay in the app. If you edit a note and later summarize the call again, your version is kept and the new one is saved next to it.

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
- API keys are kept in the iPhone's Keychain, or encrypted with a key from Android's Keystore. None are built into the app.
- Audio stays in the app and is deleted after 30 days (you can change that). It is never saved next to your notes.
- With Soniox, the upload is deleted from their servers once the transcript is back.
- The whole story, service by service, is in [PRIVACY.md](PRIVACY.md).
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

| Model | iPhone | Android | Good for |
|---|---|---|---|
| Small | 217 MB | 408 MB | Clear English, older phones |
| Large v3 Turbo | 627 MB | 1.1 GB | The best all-round choice, about 100 languages |
| Hebrew (ivrit.ai) | 900 MB | 1.1 GB | Hebrew calls |

You download one once, in Settings. On Android, the two large ones need a phone with 8 GB of memory. Long calls take a few minutes. Android goes on with the screen off; on iPhone, Callfolio has to stay open, because iOS pauses apps in the background.

## Install it

### Android

**[Download Callfolio.apk](../../releases/latest/download/Callfolio.apk)** on the phone and open it. Android asks once whether your browser may install apps.

It needs Android 10 or later on a 64-bit ARM phone, which is almost any recent one. For updates, add this page to [Obtainium](https://github.com/ImranR98/Obtainium), or download the new version over the old one. Your calls stay.

### iPhone

**The App Store version is with Apple for review.** Until it's there, you can install Callfolio yourself. Apple doesn't let people install an app straight from a web page, so there is one more step: a free tool signs Callfolio with your own Apple ID. You need iOS 18 or later.

**With [SideStore](https://docs.sidestore.io/docs/installation/prerequisites),** which needs a computer only the first time:

1. Install SideStore by following its guide.
2. In SideStore, add this source, then install Callfolio from it. Updates show up there too.

   ```
   https://raw.githubusercontent.com/Zie619/callfolio/main/altstore.json
   ```

[AltStore](https://faq.altstore.io) takes the same source. Or put **[Callfolio.ipa](../../releases/latest/download/Callfolio.ipa)** on the phone with [Sideloadly](https://sideloadly.io) on a Mac or Windows computer.

With a free Apple ID, Apple makes these apps [stop opening after 7 days](https://faq.altstore.io/altstore-classic/your-altstore) unless they are refreshed, and allows three of them at a time. The tools above can refresh them for you. Your calls stay.

### Build it yourself

```sh
git clone https://github.com/Zie619/callfolio && cd callfolio

# Android: JDK 21, the Android SDK, and the phone plugged in with USB debugging on
cd android && ./gradlew installDebug

# iPhone: a Mac with Xcode 26, `brew install xcodegen`, and the iPhone plugged in
cd ios && cp Config/Local.xcconfig.example Config/Local.xcconfig   # put in your team id and an app id
tools/install-iphone.sh
```

To look around first, start either app [with made-up calls](CONTRIBUTING.md#look-around-with-made-up-calls).

## Calls your Android phone records itself

Many Android phones have a call recorder built in, depending on the maker and the country. Turn it on in the Phone app, then go to Callfolio › Settings › *Phone's call recordings* and pick the folder where the phone keeps them. From then on, each new recording becomes a note by itself. Callfolio checks when you open it and about twice an hour. The files stay where they are.

Apps on iPhone and Android are not allowed to record a phone call themselves. To get a call in on an iPhone, share the recording to Callfolio or use a Bluetooth recorder.

## The Bluetooth recorder

Callfolio works without any hardware. If you own a FOCASE clip-on call recorder, it can also find it, download new recordings in the background, and, if you turn that on, tidy up the device after a period you set.

| Recorder | State |
|---|---|
| `S100525` | The iPhone code was developed and used with a real one. The Android code is a port of it, so far tested against a simulated recorder only |
| Other families | Written and tested against a simulated recorder only. [Reports are welcome](docs/PROTOCOL.md) |

The protocol is written down in [docs/PROTOCOL.md](docs/PROTOCOL.md), so you can build your own client. `ios/tools/fake-recorder.sh` turns a Mac into a pretend recorder, so you don't need to own one to work on it. This project is not affiliated with or endorsed by FOCASE.

## How far along is it?

Young: version 0.3 can be downloaded here, and iPhone 1.0 is waiting for Apple's review. Both apps have been tested in simulators from start to finish, with real speech models, and both have a suite of automatic tests. The cloud services are tested against stand-ins that answer the way their documentation says, not yet with every real account. The ready-made iPhone file is new, and nobody has reported back yet on installing it with SideStore or AltStore. If something doesn't work with your provider, phone or recorder, please [open an issue](../../issues/new/choose).

## How it is built

Two native apps with the same prompts, recipes, note format and look:

| | [`ios/`](ios) | [`android/`](android) |
|---|---|---|
| Language | Swift, SwiftUI | Kotlin, Jetpack Compose |
| Speech | WhisperKit and SpeakerKit | sherpa-onnx |
| Claude | HTTPS | Anthropic's Java SDK |

They are not Expo or React Native, because they depend on background Bluetooth, background work and running speech models on the phone's own chip. Where things are, how to run the tests and how to add a provider or a place to save: [CONTRIBUTING.md](CONTRIBUTING.md).

## Help wanted

- **Reports from real phones,** above all from Android phones: which model, which call recorder, what happened.
- **More places to save:** Notion, Dropbox, OneDrive.
- **Other recorders.** If you have a FOCASE model that isn't the `S100525`, a Bluetooth log helps a lot.
- **Recipes.** Share the ones that work for you.
- **More languages** for the app itself, which is in English today.

## Licence

[MIT](LICENSE). The projects Callfolio builds on are listed in [THIRD_PARTY.md](THIRD_PARTY.md). The illustrations were made with an image model.
