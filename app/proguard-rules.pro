-keep class go.** { *; }
-keep class io.nekohasekai.libbox.** { *; }
-dontwarn go.**
-dontwarn io.nekohasekai.libbox.**

# Kotlinx Serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class dev.prismbox.android.model.**$$serializer { *; }
-keepclassmembers class dev.prismbox.android.model.** {
    *** Companion;
}
-keepclasseswithmembers class dev.prismbox.android.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}
