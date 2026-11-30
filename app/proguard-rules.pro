# SyncStream proguard rules for release builds.
# WebRTC JNI surface.
-keep class org.webrtc.** { *; }

# libwebrtc's JNI_OnLoad resolves JNI Zero classes by name (org.jni_zero.JniInit).
-keep class org.jni_zero.** { *; }
-keep interface org.jni_zero.** { *; }

# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**

# Ktor references RuntimeMXBean which is unavailable on Android.
-dontwarn java.lang.management.**
# Ktor client engine internal classes.
-dontwarn io.ktor.client.engine.**
