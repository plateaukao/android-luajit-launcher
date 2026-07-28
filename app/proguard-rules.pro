# proguard is used to shrink and optimize dependencies.
-dontobfuscate
-keep class org.koreader.launcher.** { *; }
-dontwarn org.tukaani.xz.LZMAInputStream

# Onyx Boox pen SDK (onyxsdk-pen + onyxsdk-base). We call TouchHelper /
# EpdController and subclass RawInputCallback; the SDK also uses fst
# serialization internally. Keep it whole and silence warnings about its
# optional transitive references so R8 doesn't fail the release build.
-keep class com.onyx.android.sdk.** { *; }
-dontwarn com.onyx.android.sdk.**
# Optional/compile-time-only references reachable from the Onyx SDK's
# transitive deps (joda-time -> joda-convert, fst -> java.beans, etc.).
# These classes don't exist on Android and aren't used at runtime; tell R8
# not to fail the build over them.
-dontwarn org.nustaq.**
-dontwarn com.raizlabs.**
-dontwarn sun.misc.**
-dontwarn javax.**
-dontwarn org.joda.**
-dontwarn java.beans.**
-dontwarn org.slf4j.**
-dontwarn org.codehaus.**
-dontwarn com.fasterxml.**
-dontwarn org.apache.**
-dontwarn org.objenesis.**

# keep kotlin.Metadata annotations
-keepattributes RuntimeVisibleAnnotations
-keep class kotlin.Metadata { *; }

# preserve the line number information for debugging stack traces.
-keepattributes SourceFile,LineNumberTable
