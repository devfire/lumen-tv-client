# Keep kotlinx.serialization generated serializers and Companion.serializer() entry points.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.lumen.tv.data.**$$serializer { *; }
-keepclassmembers class com.lumen.tv.data.** {
    *** Companion;
}
-keepclasseswithmembers class com.lumen.tv.data.** {
    kotlinx.serialization.KSerializer serializer(...);
}
