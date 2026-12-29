# MiCam ProGuard / R8 keep rules for MISS, CS2, Tink, Room, OkHttp, MediaPipe, Serialization, and Widgets

# kotlinx.serialization (targeted — replaces blanket core.** keeps)
-keepattributes *Annotation*, InnerClasses, Signature
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep @kotlinx.serialization.Serializable class com.example.** { *; }
-keep,includedescriptorclasses class com.example.**$$serializer { *; }
-keepclassmembers class com.example.** {
    *** Companion;
}
-keepclasseswithmembers class com.example.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Android entry points, widgets, foreground services & job services
-keep class com.example.QuickPipActivity { *; }
-keep class com.example.feature.widgets.** { *; }
-keep class com.example.core.telegram.TelegramUploadJobService { *; }
-keep class com.example.feature.surveillance.SurveillanceForegroundService { *; }
-keep class com.example.ui.StopConfirmDialogActivity { *; }

# Tink cryptography & Android Keystore (keep public/internal reflective registry classes)
-keep class com.google.crypto.tink.** { *; }
-dontwarn com.google.crypto.tink.**

# Room entities, DAOs & migrations
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }
-dontwarn androidx.room.paging.**

# OkHttp & networking
-dontwarn okhttp3.**
-dontwarn okio.**
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase

# MediaPipe Tasks Vision JNI & Protobuf runtime reflection
-keep class com.google.mediapipe.** { *; }
-keep class com.google.common.flogger.** { *; }
-keep class com.google.protobuf.GeneratedMessageLite** { *; }
-keepclassmembers class * extends com.google.protobuf.GeneratedMessageLite {
    <fields>;
}
-dontwarn com.google.mediapipe.**
-dontwarn com.google.common.flogger.**
-dontwarn com.google.protobuf.**

# Preserve line numbers for Crash/Trace diagnostics
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
