plugins {
    kotlin("jvm")
    `java-library`
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    api("org.jsoup:jsoup:1.18.3")
    // org.json forma parte de Android; en el ordenador solo hace falta para compilar y probar.
    compileOnly("org.json:json:20240303")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testImplementation("org.json:json:20240303")
    testImplementation("org.w3c:epubcheck:5.2.1")
}

tasks.test {
    useJUnitPlatform()
    testLogging { events("failed"); showStandardStreams = false }
}

// Las pruebas reutilizan el sitio de prueba de la versión de escritorio.
tasks.test {
    systemProperty("wba.fixtures", rootProject.file("../tests/fixtures/site").absolutePath)
}
