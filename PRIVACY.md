# Privacy

Callfolio has no server, no account, no analytics, no ads and no crash reporting. Its makers receive nothing from you or your phone. What leaves the phone goes to the services **you** choose, straight from the phone, on your own key.

## What goes where

| Service | When | What it gets |
|---|---|---|
| Hugging Face | You download a speech model | A normal download request. Nothing about you or your calls |
| Claude, OpenAI, Gemini, OpenRouter, Groq, or a custom service | A note is written | The transcript, the date and length of the call, the name of an imported file, your recipes, your name and your list of names and jargon |
| A model on your own computer | The same | The same, but it stays on your network |
| Soniox | Only if you pick it for transcription | The audio, and your list of names and jargon. Callfolio deletes both from Soniox once the transcript is back, and when a transcription fails or you delete the call |
| Google Drive | Only if you connect it | The finished notes. Callfolio can see only the files it made there |
| iCloud, or any folder that syncs | Only if you pick such a folder | The finished notes, through that service's own app |

What each service does with your data is up to its own terms. Look for its policy on API use, which often differs from its chat app.

## Your permission

Before the first call goes to an AI service outside your own network, or to Soniox, the app asks you and says what will be sent. Without your permission nothing is sent. You can take it back at any time in Settings, with the switch under the service you use. On Android this question is coming in the next version; until then, choosing a service and adding its key is what turns sending on.

What was already sent is then in the hands of that service. To have it deleted, use that service's own settings or support, because Callfolio's makers have no access to it.

## What stays on the phone

- **Audio.** Inside the app, deleted after 30 days (you can change that). It is never put next to your notes. Audio without a transcript is kept until it has one or you delete the call.
- **Transcripts and summaries.** Inside the app until you delete the call. A note that was saved stays where it is.
- **API keys.** In the iPhone's Keychain, or on Android encrypted with a key that the phone's Keystore never gives out.
- **On Android, nothing of this goes into Google's phone backup.** On iPhone, what an app stores can be part of your own iCloud or computer backup.

## What is not saved to your notes

Personal calls, and calls in which the model finds bank details, ID numbers or passwords, stay in the app. A model makes that decision, so it can be wrong. If a call is sensitive, check. You can turn this off in Settings.

## The Bluetooth log

If you use a call recorder, Settings has a log you can attach to a bug report. It holds the times and sizes of your recordings and the messages to and from the recorder, without the recorder's password. It is sent nowhere unless you share it.

## Other people

A call has at least two people in it. In many places you need everyone's consent to record, and sending a transcript to an AI service can need it as well. Finding out what applies is up to you.

## Deleting your data

Delete a call in the app and its audio, transcript and summary are gone from the phone. Delete the app and everything in it is gone. Notes you saved to a folder or to Google Drive are your own files, so delete those there.

## Questions

Ask on [GitHub](https://github.com/Zie619/callfolio/issues). Please leave private details out, because that page is public. This policy was last changed on December 22, 2026. Changes are listed in [its history](https://github.com/Zie619/callfolio/commits/main/PRIVACY.md).
