// Compila el código Kotlin de la app contra android.jar del SDK.
// El empaquetado del APK lo hace tools/build_apk.sh.
plugins {
    kotlin("jvm")
}

val sdkDir: String = System.getenv("ANDROID_HOME")
    ?: System.getenv("ANDROID_SDK_ROOT")
    ?: "/opt/android-sdk"
val compileSdk = providers.gradleProperty("wba.compileSdk").getOrElse("35")
val androidJar = file("$sdkDir/platforms/android-$compileSdk/android.jar")

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        // LiteRT-LM y kotlinx-coroutines están compilados con un Kotlin más nuevo.
        freeCompilerArgs.add("-Xskip-metadata-version-check")
    }
}

// LiteRT-LM (vendor/litertlm): el classes.jar de cada .aar lo extrae
// tools/extract_vendor.sh en build/vendor-jars.
val vendorJars = fileTree(rootProject.file("build/vendor-jars")) { include("*.jar") }

dependencies {
    compileOnly(files(androidJar))
    implementation(project(":core"))
    implementation(vendorJars)
    // Dependencias de LiteRT-LM que están en Maven Central.
    runtimeOnly("com.google.code.gson:gson:2.14.0")
    runtimeOnly("org.jetbrains.kotlin:kotlin-reflect:2.4.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0") {
        exclude(group = "org.jetbrains.kotlin")
    }
}

// Copia las dependencias de ejecución (core, jsoup, kotlin-stdlib) para d8.
val collectRuntime by tasks.registering(Sync::class) {
    from(configurations.runtimeClasspath)
    into(layout.buildDirectory.dir("apk-libs"))
}
tasks.named("jar") { finalizedBy(collectRuntime) }

// Pruebas de humo de la parte Android con Robolectric (Android simulado en la JVM).
// El WebView de Robolectric es una simulación: el motor con navegador y el PDF
// solo se pueden probar en un dispositivo real.
dependencies {
    testImplementation(files(androidJar)) // como hace el plugin de Android en las pruebas locales
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1") {
        // Solo está en el Maven de Google (inaccesible en algunos entornos de CI).
        exclude(group = "androidx.test", module = "monitor")
        exclude(group = "androidx.test.espresso")
    }
    testImplementation(kotlin("test-junit"))
}
// Robolectric descarga el Android simulado por su cuenta; aquí lo resuelve Gradle
// (con sus reintentos y caché) y se le pasa en modo sin conexión.
val robolectricRuntime: Configuration by configurations.creating { isTransitive = false }
dependencies { robolectricRuntime("org.robolectric:android-all-instrumented:14-robolectric-10818077-i7") }
val robolectricJars by tasks.registering(Copy::class) {
    from(robolectricRuntime)
    into(layout.buildDirectory.dir("robolectric-jars"))
}
tasks.test {
    dependsOn(robolectricJars)
    systemProperty("robolectric.offline", "true")
    systemProperty("robolectric.dependency.dir", layout.buildDirectory.dir("robolectric-jars").get().asFile.absolutePath)
    systemProperty("wba.fixtures", rootProject.file("../tests/fixtures/site").absolutePath)
    maxHeapSize = "2g"
    testLogging { events("failed"); exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
