# R8 rules for release builds. Libraries ship their own consumer rules; these cover what
# R8 cannot see: JNI entry points, reflection and serialization.

# --- Logging: debug and verbose calls are removed from release builds entirely.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}

# --- TDLib (JNI looks classes and methods up by name).
-keep class org.drinkless.tdlib.** { *; }

# --- SQLCipher (native code calls back into these classes).
-keep class net.zetetic.database.** { *; }
-keep class net.zetetic.database.sqlcipher.** { *; }

# --- LiteRT / TensorFlow Lite interpreter used through JNI.
-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.gpu.**

# --- kotlinx.serialization: keep generated serializers for the app's own models.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.AnnotationsKt
-keepclassmembers class app.ptgallery.** {
    *** Companion;
}
-keepclasseswithmembers class app.ptgallery.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class app.ptgallery.**$$serializer { *; }

# --- libphonenumber loads metadata from Java resources next to its classes.
-keep class com.google.i18n.phonenumbers.** { *; }

# --- Bouncy Castle: only the lightweight Argon2 classes are referenced directly.
-dontwarn org.bouncycastle.**

# Keep line numbers so a user-supplied stack trace can be deobfuscated with the mapping file.
-keepattributes SourceFile, LineNumberTable
-renamesourcefileattribute SourceFile
