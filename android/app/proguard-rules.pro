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
