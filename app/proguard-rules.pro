# ProGuard / R8 rules for release builds (M11, v3.2.8 — minification is ON).
#
# The app leans on reflection + generated serializers in three places, and
# R8 would happily strip exactly those:
#   1. kotlinx-serialization — every @Serializable model is decoded from
#      JSON by generated serializers looked up at runtime.
#   2. supabase-kt / Ktor — plugin config + serializers resolved by class.
#   3. WebRTC (org.webrtc) — native methods + PeerConnection.Observer
#      callbacks invoked from JNI.
# When in doubt the rule below KEEPS the whole data-model package and the
# WebRTC surface; a slightly bigger APK beats a release that crashes on
# launch or decodes every list to nothing.

# --- kotlinx-serialization (standard rules) ---
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclassmembers class **$$serializer {
    *** Companion;
}
-keepclassmembers @kotlinx.serialization.Serializable class ** {
    *** Companion;
    *** serializer(...);
}
# The data models are decoded by name at runtime (PostgREST rows, Realtime
# payloads, call signals). Keep the whole package: a stripped model field
# is a silent whole-list decode failure, not a compile error.
-keep class com.mdhasibulislam.pingchat.data.** { *; }
-keepclassmembers class com.mdhasibulislam.pingchat.data.** { *; }

# --- supabase-kt / Ktor ---
-keep class io.github.jan.supabase.** { *; }
-keep class io.ktor.** { *; }
-dontwarn io.ktor.**
# Ktor's SLF4J bridge is unused on Android; silence the warning, not the build.
-dontwarn org.slf4j.**

# --- WebRTC (org.webrtc via io.github.webrtc-sdk:android) ---
-keep class org.webrtc.** { *; }
-keepclassmembers class org.webrtc.** { *; }

# --- Firebase Messaging (token + service entry points) ---
-keep class com.google.firebase.messaging.** { *; }
-dontwarn com.google.firebase.messaging.**

# --- Coil (image loading) ---
-dontwarn coil.**
-keep class coil.** { *; }

# --- ZXing (QR codes) ---
-keep class com.google.zxing.** { *; }

# --- AndroidX / Compose: the default proguard-android-optimize.txt covers
# the framework; keep the app's own entry points explicit. ---
-keep class com.mdhasibulislam.pingchat.MainActivity { *; }
-keep class com.mdhasibulislam.pingchat.PingChatApp { *; }
-keep class com.mdhasibulislam.pingchat.data.CallForegroundService { *; }
-keep class com.mdhasibulislam.pingchat.data.PingChatMessagingService { *; }
-keep class com.mdhasibulislam.pingchat.data.NotificationReplyReceiver { *; }
