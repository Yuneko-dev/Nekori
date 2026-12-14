# Injekt captures the type argument through getGenericSuperclass(). Keep the signature
# endpoints in R8 full mode without pinning the names of services or their members.
-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,AnnotationDefault
-keep,allowshrinking,allowobfuscation class uy.kohesive.injekt.api.FullTypeReference
-keep,allowshrinking,allowobfuscation class * extends uy.kohesive.injekt.api.FullTypeReference

# Voyager saves screens and Manga arguments through Java serialization. Retain only
# the serialization hooks on surviving classes and the Manga proxy's payload.
-keepclassmembers class * implements java.io.Serializable {
    java.lang.Object writeReplace();
    java.lang.Object readResolve();
}
-keepclassmembers class tachiyomi.domain.manga.model.Manga$JavaToKotlinXSerializable {
    java.lang.String data;
}

# Google HTTP Client maps Drive request parameters and JSON/OAuth responses by reflection.
-keep @interface com.google.api.client.util.Key
-keepclassmembers class com.google.api.** {
    @com.google.api.client.util.Key <fields>;
}
-keep,allowobfuscation class com.google.api.** extends com.google.api.client.json.GenericJson {
    public <init>();
}

# XmlUtil 1.0.1 ships stale service entries for providers absent on Android.
-dontwarn nl.adaptivity.xmlutil.serialization.KotlinxSerializationProvider
-dontwarn nl.adaptivity.xmlutil.util.DefaultSerializationProvider
-dontwarn nl.adaptivity.xmlutil.util.SerializationProvider
