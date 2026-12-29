# MiCam ProGuard / R8 keep rules for MISS, CS2, Tink, Room, OkHttp, MediaPipe, Serialization, and Widgets

# kotlinx.serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.example.**$$serializer { *; }
-keepclassmembers class com.example.** {
    *** Companion;
}
-keepclasseswithmembers class com.example.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# Core protocol / stream / RDT / Telegram models
-keep class com.example.core.protocol.** { *; }
-keep class com.example.core.stream.** { *; }
-keep class com.example.core.rdt.** { *; }
-keep class com.example.core.telegram.** { *; }
-keep class com.example.core.updater.** { *; }
-keep class com.example.core.logging.** { *; }
-keep class com.example.core.data.datastore.** { *; }

# Widgets, QuickPipActivity & WidgetLiveFeedService
-keep class com.example.QuickPipActivity { *; }
-keep class com.example.feature.widgets.** { *; }

# Tink cryptography & Android Keystore
-keep class com.google.crypto.tink.** { *; }
-dontwarn com.google.crypto.tink.**
-keep class com.google.crypto.tink.proto.** { *; }

# Room entities, DAOs & migrations
-keep class * extends androidx.room.RoomDatabase
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }
-dontwarn androidx.room.paging.**

# OkHttp & networking
-dontwarn okhttp3.**
-dontwarn okio.**
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase

# MediaPipe Tasks Vision JNI
-keep class com.google.mediapipe.** { *; }
-keep class com.google.protobuf.** { *; }
-dontwarn com.google.mediapipe.**
-dontwarn com.google.protobuf.**

# Preserve line numbers for Crash/Trace diagnostics
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
