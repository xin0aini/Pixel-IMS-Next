# Pixel IMS Next release keep rules.
# The app reaches hidden system services by reflection and runs code in other
# processes (Shizuku user service, instrumentation broker), so R8 must not
# rename or strip its own classes or the Shizuku API surface.

# App code: activities, instrumentation, AIDL stubs, privileged service.
-keep class io.github.xin0aini.pixelimsnext.** { *; }
-keep interface io.github.xin0aini.pixelimsnext.** { *; }

# Shizuku API/provider (binder IPC, reflection, manifest-declared provider).
-keep class dev.rikka.shizuku.** { *; }
-keep class rikka.shizuku.** { *; }
-dontwarn dev.rikka.shizuku.**
-dontwarn rikka.shizuku.**

# Kotlin/Compose runtime metadata used by reflection-based tooling.
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod
-dontwarn kotlin.**
-dontwarn androidx.compose.**
