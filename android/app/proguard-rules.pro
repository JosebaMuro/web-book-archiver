# Reglas de R8 para el APK (el empaquetado no usa el plugin de Android,
# así que hay que conservar a mano los componentes declarados en el manifiesto).
-keep class com.webbookarchiver.app.MainActivity { <init>(); }
-keep class com.webbookarchiver.app.ArchiveService { <init>(); }
-keep class com.webbookarchiver.app.ArchiveFileProvider { <init>(); }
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
