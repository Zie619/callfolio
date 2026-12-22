# sherpa-onnx reads these classes from native code.
-keep class com.k2fsa.sherpa.onnx.** { *; }
# An annotation the Claude SDK's telemetry library was compiled with. Nothing uses it when the app runs.
-dontwarn com.google.auto.value.AutoValue
