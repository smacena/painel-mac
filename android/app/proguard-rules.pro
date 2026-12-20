# kotlinx-serialization: manter serializers gerados e campos @Serializable.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keep,includedescriptorclasses class br.dev.painelmac.**$$serializer { *; }
-keepclassmembers class br.dev.painelmac.** {
    *** Companion;
}
-keepclasseswithmembers class br.dev.painelmac.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class br.dev.painelmac.data.model.** { *; }
-keep class br.dev.painelmac.data.local.** { *; }
-keep class br.dev.painelmac.clipboard.** { *; }
# OkHttp / ML Kit / CameraX trazem suas próprias regras de consumidor.
-dontwarn okhttp3.**
-dontwarn okio.**
