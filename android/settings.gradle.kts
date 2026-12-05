// Web Book Archiver para Android.
//
// El módulo :core es Kotlin/JVM puro (rastreo, filtro de anuncios, extracción,
// EPUB, HTML del PDF) y se prueba con JUnit en el ordenador.
// El módulo :app compila la interfaz Android contra android.jar; el APK lo
// empaquetan las herramientas del SDK (aapt2, d8, zipalign, apksigner) desde
// tools/build_apk.sh, sin depender del Android Gradle Plugin.
pluginManagement {
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}
dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}
rootProject.name = "web-book-archiver-android"
include(":core", ":app")
