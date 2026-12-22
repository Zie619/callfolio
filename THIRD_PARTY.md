# What Callfolio is built on

None of the speech models is in this repository or in the app. The phone downloads the one you pick.

## iPhone

| What | Licence | How Callfolio uses it |
|---|---|---|
| [argmax-oss-swift](https://github.com/argmaxinc/argmax-oss-swift) (WhisperKit, SpeakerKit) | MIT | Runs the speech models on the phone |
| [Whisper](https://github.com/openai/whisper) by OpenAI, converted by [Argmax](https://huggingface.co/argmaxinc/whisperkit-coreml) | MIT | Small and Large v3 Turbo speech models |
| [ivrit.ai Whisper Large v3 Turbo](https://huggingface.co/ivrit-ai/whisper-large-v3-turbo) | Apache 2.0 | The Hebrew speech model, in [this Core ML conversion](https://huggingface.co/eranshir/ivrit-ai-whisper-large-v3-turbo-coreml-int8) (MIT) |
| [pyannote speaker diarization](https://huggingface.co/pyannote/speaker-diarization-community-1), converted by [Argmax](https://huggingface.co/argmaxinc/speakerkit-coreml) | CC BY 4.0 | Tells speakers apart |
| [opencore-amr](https://sourceforge.net/projects/opencore-amr/) | Apache 2.0 | Decodes AMR audio from some recorders (`ios/Vendor/`) |

## Android

| What | Licence | How Callfolio uses it |
|---|---|---|
| [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx), with [ONNX Runtime](https://github.com/microsoft/onnxruntime) inside | Apache 2.0, MIT | Runs the speech models on the phone |
| [Whisper](https://github.com/openai/whisper) by OpenAI, converted by the author of sherpa-onnx ([Small](https://huggingface.co/csukuangfj/sherpa-onnx-whisper-small), [Turbo](https://huggingface.co/csukuangfj/sherpa-onnx-whisper-turbo)) | MIT; the conversions state none of their own | Small and Large v3 Turbo speech models |
| [ivrit.ai Whisper Large v3 Turbo](https://huggingface.co/ivrit-ai/whisper-large-v3-turbo) | Apache 2.0 | The Hebrew speech model, in [this conversion](https://huggingface.co/Ibrerhim/sherpa-ivrit-whisper), which states no licence of its own |
| [pyannote segmentation 3.0](https://huggingface.co/pyannote/segmentation-3.0), in [this conversion](https://huggingface.co/csukuangfj/sherpa-onnx-pyannote-segmentation-3-0) | MIT | Finds where the speaker changes |
| [WeSpeaker ResNet34-LM](https://huggingface.co/Wespeaker/wespeaker-voxceleb-resnet34-LM), in [this conversion](https://huggingface.co/csukuangfj/speaker-embedding-models) | CC BY 4.0 | Tells voices apart |
| [Anthropic Java SDK](https://github.com/anthropics/anthropic-sdk-java) | Apache 2.0 | Talks to Claude |
| [OkHttp](https://github.com/square/okhttp) | Apache 2.0 | Talks to the other services |
| [AndroidX, Jetpack Compose](https://developer.android.com/jetpack/androidx) and [Kotlin](https://github.com/JetBrains/kotlin) libraries | Apache 2.0 | The interface, background work and storage |
| [Google Play services, Auth](https://developers.google.com/android/guides/setup) | [Android SDK terms](https://developer.android.com/studio/terms) | Google Drive sign-in, only in builds that turn it on |
