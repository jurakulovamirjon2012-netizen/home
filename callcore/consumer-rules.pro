# ---- WebRTC (io.getstream:stream-webrtc-android / org.webrtc) ----
# libjingle_peerconnection_so calls back into these classes through JNI by name.
-keep class org.webrtc.** { *; }
-keepclassmembers class org.webrtc.** { native <methods>; }
-dontwarn org.webrtc.**
-keep class org.jni_zero.** { *; }
-dontwarn org.jni_zero.**

# ---- Firebase Realtime Database ----
# Signaling uses plain Map<String, Any?> payloads (no reflection-mapped POJOs), so only the SDK itself is kept.
-keepattributes Signature,*Annotation*,InnerClasses,EnclosingMethod
-keep class com.google.firebase.database.** { *; }
-dontwarn com.google.firebase.**

# ---- callcore models that are read reflectively from intents (enums by name) ----
-keepclassmembers enum com.amirjon.callcore.** { *; }
