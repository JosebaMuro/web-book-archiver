package com.webbookarchiver.core

import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files

/** Servidor HTTP local con una copia del sitio de prueba (como conftest.py). */
class TestSite : AutoCloseable {
    val dir: File = Files.createTempDirectory("wba-site").toFile()
    private val server: HttpServer
    val url: String

    init {
        File(System.getProperty("wba.fixtures")).copyRecursively(dir)
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            if (path.startsWith("/redirige")) {
                ex.responseHeaders.add("Location", "/docs/intro.html")
                ex.sendResponseHeaders(301, -1)
                ex.close()
                return@createContext
            }
            var f = File(dir, path.removePrefix("/"))
            if (f.isDirectory) f = File(f, "index.html")
            if (!f.isFile) {
                val msg = "no encontrado".toByteArray()
                ex.sendResponseHeaders(404, msg.size.toLong())
                ex.responseBody.use { it.write(msg) }
                return@createContext
            }
            val ct = when (f.extension.lowercase()) {
                "html" -> "text/html; charset=utf-8"
                "png" -> "image/png"
                "mp3" -> "audio/mpeg"
                "txt" -> "text/plain"
                else -> "application/octet-stream"
            }
            ex.responseHeaders.add("Content-Type", ct)
            val bytes = f.readBytes()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.executor = java.util.concurrent.Executors.newFixedThreadPool(4)
        server.start()
        url = "http://127.0.0.1:${server.address.port}"
    }

    override fun close() {
        server.stop(0)
        dir.deleteRecursively()
    }
}
