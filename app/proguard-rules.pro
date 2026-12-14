# ExamMaker Host — Release R8 / ProGuard Configuration (SEC-P2.5-02)

# Preserve generic signatures, annotations, and inner-class metadata required by
# kotlinx.serialization, Room, and Ktor reflective call sites.
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations

# --- kotlinx.serialization ---
-keep,includedescriptorclasses class com.exammaker.engine.**$$serializer { *; }
-keepclassmembers class com.exammaker.engine.** {
    *** Companion;
}
-keepclasseswithmembers class com.exammaker.engine.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.example.host.**$$serializer { *; }
-keepclassmembers class com.example.host.** {
    *** Companion;
}
-keepclasseswithmembers class com.example.host.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep @kotlinx.serialization.Serializable class * { *; }
-keepclassmembers class * {
    @kotlinx.serialization.SerialName <fields>;
}

# --- Engine wire & persistence models ---
-keep class com.exammaker.engine.model.** { *; }
-keep class com.exammaker.engine.teacher.** { *; }
-keep class com.exammaker.engine.backup.** { *; }
-keep class com.exammaker.engine.readiness.** { *; }
-keep class com.exammaker.engine.certification.** { *; }

# --- Room Database, DAOs, and Entities ---
-keep class com.example.host.persistence.** { *; }
-keep class * extends androidx.room.RoomDatabase { *; }
-keep @androidx.room.Entity class * { *; }
-keep @androidx.room.Dao interface * { *; }

# --- Ktor & Netty HTTPS/WSS Server ---
# ExamHttpServer reflects on io.ktor.server.application.Application's internal constructor.
-keep class io.ktor.server.application.Application {
    public <init>(...);
    <init>(...);
}
-keep class io.ktor.** { *; }
-keep class io.netty.** { *; }

# --- BouncyCastle lightweight crypto (Ed25519 & X.509 certificate generation) ---
-keep class org.bouncycastle.** { *; }

# --- Strip verbose/debug/info Android logs in release builds ---
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

# --- Optional JVM/native Netty, BouncyCastle, and SLF4J references unavailable on Android ---
-dontwarn io.netty.**
-dontwarn io.ktor.**
-dontwarn org.bouncycastle.**
-dontwarn org.slf4j.**
-dontwarn org.conscrypt.**
-dontwarn org.eclipse.jetty.**
-dontwarn org.openjsse.**
-dontwarn com.aayushatharva.brotli4j.**
-dontwarn com.ning.compress.**
-dontwarn com.jcraft.jzlib.**
-dontwarn lzma.sdk.**
-dontwarn net.jpountz.**
-dontwarn com.github.luben.zstd.**
-dontwarn com.google.protobuf.**
-dontwarn com.google.errorprone.**
-dontwarn javax.naming.**
-dontwarn javax.activation.**
-dontwarn javax.servlet.**
-dontwarn java.lang.management.**
-dontwarn sun.misc.**
-dontwarn com.sun.**
-dontwarn kotlin.reflect.**
