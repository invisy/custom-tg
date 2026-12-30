-keep class org.telegram.whisper.WhisperNative { *; }
-keep interface org.telegram.whisper.WhisperNative$Listener { *; }
-keepclassmembers class * implements org.telegram.whisper.WhisperNative$Listener {
    void onPartial(byte[]);
}
