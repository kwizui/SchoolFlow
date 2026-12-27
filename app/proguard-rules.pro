# =====================================================================
# SchoolFlow 2.9 Beta — Tightened R8 / ProGuard Rules
# =====================================================================

# Preserve clean stack traces for diagnostics
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Kotlinx Serialization 1.9+ ships conditional consumer rules (kotlinx-serialization-r8.pro).
# Retain only minimal enum valueOf/values safety where names are decoded defensively.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers enum app.schoolflow.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Room Database constructors (room-runtime ships consumer rules; avoid blanket { *; })
-keep class * extends androidx.room.RoomDatabase {
    void <init>();
}

# Manifest-referenced Activity (Hilt @EntryPoint and WorkManager ListenableWorker ship consumer rules)
-keep class app.schoolflow.diary.DiaryOAuthRedirectActivity {
    public <init>();
}

# Android AppWidgetProviders & BroadcastReceivers (AAPT keeps manifest components; keep constructors only)
-keep class * extends android.appwidget.AppWidgetProvider {
    public <init>();
}
-keep class app.schoolflow.widget.SchoolWakeReceiver {
    public <init>();
}

# Tesseract4Android / Leptonica (JNI native bindings — MUST NOT be stripped or obfuscated)
-keep class com.googlecode.tesseract.** { *; }
-keep class com.googlecode.leptonica.** { *; }
-dontwarn com.googlecode.tesseract.**
-dontwarn com.googlecode.leptonica.**

# Google Credential Manager & Google Identity Services rely on consumer rules bundled in
# credentials-play-services-auth (blanket -keep class androidx.credentials.** kept ~3,832 unused seeds!).
-dontwarn androidx.credentials.**
-dontwarn com.google.android.libraries.identity.googleid.**

# Coroutines debugging probes are not needed in release builds
-assumenosideeffects class kotlinx.coroutines.DebugKt {
    boolean getDEBUG() return false;
    boolean getRECOVER_STACK_TRACES() return false;
}
# Strip verbose/debug/info logging calls in release builds (preserve warnings and errors)
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

