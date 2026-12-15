# Reglas de R8 para el APK (el empaquetado no usa el plugin de Android,
# así que hay que conservar a mano los componentes declarados en el manifiesto).
-keep class com.webbookarchiver.app.MainActivity { <init>(); }
-keep class com.webbookarchiver.app.ArchiveService { <init>(); }
-keep class com.webbookarchiver.app.ArchiveFileProvider { <init>(); }
-keep class com.webbookarchiver.app.AiActivity { <init>(); }
-keep class com.webbookarchiver.app.AiService { <init>(); }
-keep class com.webbookarchiver.app.ReaderActivity { <init>(); }
-keep class com.webbookarchiver.app.BrowserActivity { <init>(); }
-keep class com.webbookarchiver.app.GraphActivity { <init>(); }
-keep class com.webbookarchiver.app.AvatarActivity { <init>(); }
-keep class com.webbookarchiver.app.InfinitoEditorActivity { <init>(); }
-keepclassmembers class com.webbookarchiver.app.InfinitoEditorActivity$Bridge { @android.webkit.JavascriptInterface <methods>; }
# JNI (native/wbllama_jni.cpp): los nombres de la clase, de sus métodos nativos
# y de los métodos de retrollamada se buscan por nombre desde C++.
-keep class com.webbookarchiver.core.llm.LlamaNative { *; }
-keep interface com.webbookarchiver.core.llm.NativeGenerationCallback { *; }
-keepclassmembers class * implements com.webbookarchiver.core.llm.NativeGenerationCallback {
    boolean onPiece(byte[]);
    void onPromptTokens(int);
}
-keepclasseswithmembernames,includedescriptorclasses class * { native <methods>; }
# Accede a constructores visibles solo dentro del paquete android.print.
-keep class android.print.** { *; }
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod
-renamesourcefileattribute SourceFile
-dontwarn org.jetbrains.annotations.**
-dontwarn javax.annotation.**
-dontwarn org.jspecify.**
# jsoup tiene un cliente HTTP opcional (java.net.http) que la app no usa.
-dontwarn java.net.http.**
-dontwarn org.jsoup.helper.HttpClientExecutor**
-dontwarn org.jsoup.helper.**

# LiteRT-LM (Gemma 4 en GPU/NPU): el código nativo llama por JNI a sus clases y
# usa reflexión (kotlin-reflect, gson) con sus nombres.
-keep class com.google.ai.edge.litertlm.** { *; }
-keep class com.google.ai.edge.litert.** { *; }
-keep class org.tensorflow.lite.** { *; }
-keep @org.tensorflow.lite.annotations.UsedByReflection class *
-keepclassmembers class * { @org.tensorflow.lite.annotations.UsedByReflection *; }
-keep class com.google.gson.** { *; }
-dontwarn com.google.ai.edge.**
-dontwarn org.tensorflow.lite.**
-dontwarn kotlinx.coroutines.**
-dontwarn kotlin.reflect.jvm.internal.**
-dontwarn com.google.errorprone.annotations.**
-dontwarn androidx.annotation.**
