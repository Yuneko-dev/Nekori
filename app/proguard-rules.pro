# Keep metadata attributes for serialization and reflection endpoints in R8 full mode
# without pinning the names of services or their members.
-keepattributes Signature,InnerClasses,EnclosingMethod,RuntimeVisibleAnnotations,AnnotationDefault

# Error summaries, reader categories and Throwable.toString() expose exception names.
# Preserve those names across modules/dependencies, but still shrink unused exceptions
# and optimize their code. Members and unrelated classes remain eligible for obfuscation.
-keep,allowshrinking,allowoptimization class * extends java.lang.Throwable

# Voyager saves screens and Manga arguments through Java serialization. Retain only
# the serialization hooks on surviving classes and the Manga proxy's payload.
-keepclassmembers class * implements java.io.Serializable {
    java.lang.Object writeReplace();
    java.lang.Object readResolve();
}
-keepclassmembers class * implements java.io.Externalizable {
    public <init>();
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
