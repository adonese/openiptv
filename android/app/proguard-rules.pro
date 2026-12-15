-keep class androidx.media3.session.** { *; }
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**

# JNI resolves this candidate parser by its fully qualified class/method name.
-keepclasseswithmembernames,includedescriptorclasses class dev.mohamed.openiptv.domain.NativeTitleParser {
    native <methods>;
}

# Debug/verbose diagnostics must not compete with focus traversal on two-core television devices.
# Debug builds remain unminified and retain the full logs.
-assumenosideeffects class android.util.Log {
    public static int d(...);
    public static int v(...);
}
