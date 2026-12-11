# Main App (Ultron) release rules. minSdk 25.
# WebRTC + Firebase rules come from :callcore consumer-rules.pro automatically.

# OkHttp / Okio
-dontwarn okhttp3.internal.platform.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# org.json is part of the Android framework; nothing to keep.
# Views inflated from XML by class name
-keep class com.amirjon.smarthome.**View { <init>(...); }
-keep class com.amirjon.callcore.ui.** { <init>(...); }

# Keep line numbers for readable crash reports
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
