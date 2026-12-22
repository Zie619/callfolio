# What Callfolio is built on

| What | Licence | How Callfolio uses it |
|---|---|---|
| [argmax-oss-swift](https://github.com/argmaxinc/argmax-oss-swift) (WhisperKit, SpeakerKit) | MIT | Runs the speech models on the phone |
| [Whisper](https://github.com/openai/whisper) by OpenAI, converted by [Argmax](https://huggingface.co/argmaxinc/whisperkit-coreml) | MIT | Small and Large v3 Turbo speech models, downloaded on request |
| [ivrit.ai Whisper Large v3 Turbo](https://huggingface.co/ivrit-ai/whisper-large-v3-turbo) | Apache 2.0 | The Hebrew speech model, in [this Core ML conversion](https://huggingface.co/eranshir/ivrit-ai-whisper-large-v3-turbo-coreml-int8) (MIT), downloaded on request |
| [pyannote speaker diarization](https://huggingface.co/pyannote/speaker-diarization-community-1), converted by [Argmax](https://huggingface.co/argmaxinc/speakerkit-coreml) | CC BY 4.0 | Tells speakers apart, downloaded on first use |
| [opencore-amr](https://sourceforge.net/projects/opencore-amr/) | Apache 2.0 | Decodes AMR audio from some recorders (`Vendor/`) |
