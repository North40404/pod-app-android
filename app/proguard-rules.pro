# R8 rules for Pod App Android release (M3).
#
# UniFFI generated bindings + JNA: `FfiCore` is created through JNA dynamic proxy
# (`Native.load(..., FfiCoreInterface::class.java)`), callback interfaces implement
# `com.sun.jna.Callback`, and records/unions are instantiated by reflection.
# Keep the whole generated package and JNA; stripping any of these breaks the native bridge.
-keep class com.pod.core.** { *; }
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.Structure { *; }
-keep class * implements com.sun.jna.Callback { *; }
-keep class * extends com.sun.jna.Library { *; }
-dontwarn com.sun.jna.**
-dontwarn java.awt.**

# Keep enum values / annotations used by serialization in markdown-renderer dependencies.
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault,InnerClasses,EnclosingMethod,Signature

# kotlinx.serialization / Ktor / Coil bundled by markdown-renderer: consumer rules cover most;
# silence optional reflective integrations not shipped on Android.
-dontwarn org.slf4j.**
-dontwarn io.ktor.**
-dontwarn coil3.**
