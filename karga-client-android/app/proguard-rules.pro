# Karga keeps. X2-A (HQ4-03) turns minification on for real, so these are no
# longer staged — they are load-bearing. Every wire model is kotlinx.serialization
# and R8 full mode removes anything it cannot see called statically, which on
# this app means "every model the app decodes".

# The EdDSA fallback keypair (net.i2p.crypto:eddsa) references sun.security.x509,
# which does not exist on Android. Without this the R8 build fails outright:
# "Missing class sun.security.x509.X509Key (referenced from EdDSAEngine.engineInitVerify)".
-dontwarn sun.security.x509.**

# kotlinx.serialization reaches models reflectively. Signature carries the
# generic type arguments (List<EntryDto> loses its element type without it);
# RuntimeVisibleAnnotations/AnnotationDefault are what @Serializable and
# @SerialName resolve to at runtime.
-keepattributes Signature, *Annotation*, InnerClasses, RuntimeVisibleAnnotations, AnnotationDefault
-dontnote kotlinx.serialization.**

# --- app models (contract/generated/*, EntryDto, …) ---
-keep,includedescriptorclasses class com.karga.android.**$$serializer { *; }
-keepclassmembers class com.karga.android.** {
    *** Companion;
}
# companion serializer() lookups, incl. the generic serializer(typeOf<T>()) paths
-keepclasseswithmembers class com.karga.android.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# --- kotlinx.serialization's own Json/JsonElement built-in serializers ---
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# OkHttp 5.5 and WorkManager 2.12 ship their own consumer rules (verified by
# unzip in HQ4 §5.3); firebase-messaging ships none but is reached only as a
# manifest component. The app has no Room and zero Class.forName/getDeclaredMethod.
