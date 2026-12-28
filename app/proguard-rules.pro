# ==============================================================================
# Esp_Droid_Flash R8 rules
# Derived from the supplied hardening template, retaining rules needed by the
# actual project and avoiding unsafe/unused aggressive directives.
# ==============================================================================

# Remove Android log calls in optimized release builds.
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
    public static int i(...);
    public static int w(...);
    public static int e(...);
    public static int wtf(...);
}

# Repackage obfuscated classes. Do not add the template's duplicate empty
# -repackageclasses or -overloadaggressively directive; the latter is unnecessary
# for this app and can make reflective code harder to diagnose.
-repackageclasses 'x'
-allowaccessmodification
-renamesourcefileattribute SourceFile
-keepattributes SourceFile,LineNumberTable,RuntimeVisibleAnnotations,RuntimeVisibleParameterAnnotations,AnnotationDefault,Signature,InnerClasses,EnclosingMethod

# Android components instantiated by the framework.
-keep public class * extends android.app.Activity
-keep public class * extends android.app.Service
-keep public class * extends android.content.BroadcastReceiver
-keep public class * extends android.content.ContentProvider
-keep class com.rootdeck.espdroid.espdroidflash.MainActivity { *; }
-keep class com.rootdeck.espdroid.espdroidflash.service.EspFlashForegroundService { *; }

# Parcelable, enum and JNI entry-point conventions.
-keepclassmembers class * implements android.os.Parcelable {
    public static final ** CREATOR;
}
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepclasseswithmembernames class * {
    native <methods>;
}

# usb-serial-for-android discovers serial drivers through reflection.
-keep class com.hoho.android.usbserial.driver.** { *; }
-dontwarn com.hoho.android.usbserial.driver.**

# OkHttp optional security-provider integrations.
-dontwarn org.bouncycastle.jsse.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**

# Kotlin coroutine dispatcher discovery uses class-name based lookup.
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler

# Keep generated build constants referenced by runtime repositories.
-keep class com.rootdeck.espdroid.espdroidflash.BuildConfig { *; }
-keep class com.esp.flash.BuildConfig { *; }
