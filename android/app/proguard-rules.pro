# Companion R8 keep rules (v0.9.0).
# Native methods (OpenVPN3 JNI) must keep names/signatures.
-keepclasseswithmembernames class * {
    native <methods>;
}
# OpenVPN engine: JNI callbacks + VpnService plumbing.
-keep class io.github.tim06.** { *; }
-keep class de.blinkt.** { *; }
# ML Kit barcode scanning (consumer rules ship with the lib;
# these cover its reflective model loading).
-keep class com.google.mlkit.** { *; }
-keep class com.google.android.gms.internal.mlkit_** { *; }
# CameraX / WorkManager entry points.
-keep class androidx.camera.** { *; }
-keep class androidx.work.** { *; }
-keep class * extends androidx.work.ListenableWorker {
    <init>(android.content.Context, androidx.work.WorkerParameters);
}
# App entry points named from the manifest / widgets.
-keep class com.shawnrodis.homesteadcompanion.** extends android.appwidget.AppWidgetProvider { *; }
-keep class com.shawnrodis.homesteadcompanion.** extends android.app.Service { *; }
-keep class com.shawnrodis.homesteadcompanion.** extends android.content.BroadcastReceiver { *; }
# Diagnostics: keep line numbers for stack traces.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile

# Delta updates: only the bzip2 stream is used; the rest of
# commons-compress references optional codecs R8 strips.
-keep class org.apache.commons.compress.compressors.bzip2.** { *; }
-dontwarn org.apache.commons.compress.**
