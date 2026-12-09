package com.webbookarchiver.core.llm

import com.webbookarchiver.core.Block
import com.webbookarchiver.core.Page
import org.json.JSONObject
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Modelo local con visión de prueba: guarda lo que recibe. */
class FakeVisionLocal(private val answer: String = "Un diagrama del punto de cadeneta.") : LocalModelProvider {
    val requests = mutableListOf<ChatRequest>()
    override fun availableModelName() = "gemma-4-E4B-it-gpu"
    override fun supportsVision() = true
    override fun chat(request: ChatRequest, sink: TokenSink?): ChatResult {
        requests += request
        return ChatResult("<|channel>thought\nmiro la imagen<channel|>$answer", "local", "gemma", 10, 5)
    }
}

class VisionTest {
    private fun site(dir: File): List<Page> {
        File(dir, "media").mkdirs()
        File(dir, "media/foto.png").writeBytes(ByteArray(8000))
        File(dir, "media/icono.png").writeBytes(ByteArray(300)) // adorno: no se envía
        return listOf(
            Page("https://e/1", 0, "Cadeneta", listOf(
                Block("text", "Texto corto sobre la cadeneta.", tag = "p"),
                Block("image", path = "media/foto.png"),
                Block("image", path = "media/icono.png"),
                Block("image", path = "media/foto.png", alt = "ya tiene"),
            )),
        )
    }

    @Test
    fun describesImagesWithoutAltUsingLocalVision(@TempDir dir: File) {
        val local = FakeVisionLocal()
        val router = Router(TestConfig(emptyList()), local)
        val out = ImageDescriber(router, dir).describeAll(site(dir))
        assertEquals(1, local.requests.size)
        assertEquals("local", local.requests[0].model)
        assertEquals(listOf(File(dir, "media/foto.png").absolutePath), local.requests[0].messages.last().images)
        val imgs = out[0].blocks.filter { it.type == "image" }
        assertEquals("Un diagrama del punto de cadeneta.", imgs[0].alt) // sin el razonamiento
        assertEquals(null, imgs[1].alt)
        assertEquals("ya tiene", imgs[2].alt)
    }

    @Test
    fun summaryAttachesImagesAndThinkingRetry(@TempDir dir: File) {
        val local = FakeVisionLocal("Resumen con la imagen.")
        val s = Summarizer(Router(TestConfig(emptyList()), local), siteDir = dir, vision = true)
        // Poco texto pero con imagen: con visión también se resume.
        assertEquals("Resumen con la imagen.", s.summarize(site(dir)[0]))
        assertEquals(1, local.requests.last().messages.last().images.size)
        assertTrue(local.requests.last().hasImages)
        // Sin visión, la misma página no tiene texto suficiente.
        assertEquals(null, Summarizer(Router(TestConfig(emptyList()), local)).summarize(site(dir)[0]))
    }

    @Test
    fun openAiImagePartsBecomeFiles() {
        val png = java.util.Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))
        val req = ChatRequest.fromJson(JSONObject("""
            {"model":"local","messages":[{"role":"user","content":[
              {"type":"text","text":"¿Qué pone?"},
              {"type":"image_url","image_url":{"url":"data:image/png;base64,$png"}}]}]}
        """.trimIndent()))
        val img = File(req.messages[0].images.single())
        assertEquals("¿Qué pone?", req.messages[0].content)
        assertEquals(listOf<Byte>(1, 2, 3), img.readBytes().toList())
    }

    @Test
    fun catalogDefaultsToGemma4AndFiltersNpuModelsByChip() {
        assertEquals("gemma4-e4b", ModelCatalog.BY_REASONING.first().id)
        assertEquals("gemma4-e4b", ModelCatalog.recommended("Google Tensor G4", 12_000).id)
        assertEquals("gemma4-e2b", ModelCatalog.recommended("QTI SM8550", 6_000).id)
        assertTrue(ModelCatalog.forDevice("Google Tensor G5").any { it.npuChip == "Tensor G5" })
        assertTrue(ModelCatalog.forDevice("QTI SM8650").none { it.npuChip != null })
        assertEquals(ModelEntry.ENGINE_LITERT, ModelCatalog.engineOf("gemma-4-E4B-it-gpu.litertlm"))
    }
}
