# Keep JNI entry points for OverdoseNative
-keep class com.overdose.player.audio.OverdoseNative { *; }

# Keep ONNX Runtime JNI bindings and classes
-keep class ai.onnxruntime.** { *; }
-dontwarn ai.onnxruntime.**
