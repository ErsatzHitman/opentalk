# Rust finds its JNI functions by the exact symbol Java_com_opentalk_android_OpenTalkCore_<name>:
# renaming OpenTalkCore or any external method would crash on first use.
-keep class com.opentalk.android.OpenTalkCore { native <methods>; }
-keepclasseswithmembernames class * { native <methods>; }

# kotlinx.serialization: keep $serializer companions and the Companion.serializer() lookups of every
# @Serializable class the app (and the JSON bridge to Rust) uses.
-keepattributes *Annotation*, InnerClasses, Signature, EnclosingMethod
-dontnote kotlinx.serialization.AnnotationsKt

-keepclassmembers class com.opentalk.android.model.** {
    *** Companion;
}
-keepclasseswithmembers class com.opentalk.android.model.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.opentalk.android.model.**$$serializer { *; }

-keepclassmembers class com.opentalk.android.core.** {
    *** Companion;
}
-keepclasseswithmembers class com.opentalk.android.core.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.opentalk.android.core.**$$serializer { *; }

# DTOs other packages declare for their own JSON (data layer, UI) follow the same shape.
-keepclassmembers class com.opentalk.android.data.** {
    *** Companion;
}
-keepclasseswithmembers class com.opentalk.android.data.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.opentalk.android.data.**$$serializer { *; }

# OkHttp / Okio ship their own consumer rules; these only silence optional-platform warnings.
-dontwarn org.bouncycastle.**
-dontwarn org.conscrypt.**
-dontwarn org.openjsse.**
