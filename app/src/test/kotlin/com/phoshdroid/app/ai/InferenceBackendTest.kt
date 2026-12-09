package com.phoshdroid.app.ai

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class InferenceBackendTest {
    private val bundled = File(LlamaCppFixtures.repoRoot, "app/src/main/assets/models.json")

    @Test
    fun `an entry without a backend field is a TensorFold entry`() {
        assertEquals(InferenceBackend.TENSORFOLD, InferenceBackend.fromCatalogue(null))
        val catalogue =
            ModelCatalogue.parse(
                """{"version":1,"models":[{"id":"m","name":"M","arch":"q","weights_gib":1.0,"path":"M","status":"expected","licence":"x"}]}""",
            )
        assertEquals(InferenceBackend.TENSORFOLD, catalogue.models.single().backend)
        assertNull(catalogue.models.single().llamaCpp)
    }

    @Test
    fun `resolves llamacpp and refuses an unknown backend name instead of guessing`() {
        assertEquals(InferenceBackend.LLAMACPP, InferenceBackend.fromCatalogue("llamacpp"))
        assertEquals(InferenceBackend.TENSORFOLD, InferenceBackend.fromCatalogue("tensorfold"))
        assertThrows(IllegalArgumentException::class.java) { InferenceBackend.fromCatalogue("llama.cpp") }
        val error =
            assertThrows(IllegalArgumentException::class.java) {
                ModelCatalogue.parse(LlamaCppFixtures.catalogueJson().replace("\"llamacpp\"", "\"vllm\""))
            }
        assertTrue(error.message!!.contains("unknown backend 'vllm'"), error.message)
    }

    @Test
    fun `the bundled catalogue resolves Qwen3_5 to TensorFold and the Qwen4 GGUF to llama_cpp`() {
        val catalogue = bundled.inputStream().use(ModelCatalogue::parse)
        val byBackend = catalogue.models.groupBy { it.backend }
        assertEquals(listOf("qwen35-2b-mlx4", "qwen35-9b-mlx4"), byBackend[InferenceBackend.TENSORFOLD]!!.map { it.id })
        val qwen4 = byBackend[InferenceBackend.LLAMACPP]!!.single()
        assertTrue(byBackend[InferenceBackend.TENSORFOLD]!!.all { it.llamaCpp == null })

        val spec = qwen4.llamaCpp!!
        assertEquals("Qwen4-35B-A3B-UD-IQ2_XXS-00001-of-00002.gguf", spec.modelFile)
        assertEquals(32768, spec.context)
        assertEquals(8, spec.ubatch)
        assertEquals(MoePagerSpec(pool = 64, bias = 0.005, readers = 4, overlap = true), spec.pager)
        assertEquals(4.5, qwen4.ramGib, 0.0001)
        val download = qwen4.download!!
        assertEquals(2, download.files.size)
        assertTrue(download.files.all { it.sha256 != null })
        assertEquals(21.79, download.totalBytes / RamGate.BYTES_PER_GIB.toDouble(), 0.005)
        assertEquals(
            "https://huggingface.co/unsloth/Qwen4-35B-A3B-GGUF/resolve/85a51187d937d87d799be9a10fa30732ee31432c/" +
                "UD-IQ2_XXS/Qwen4-35B-A3B-UD-IQ2_XXS-00001-of-00002.gguf",
            download.fileUrl(download.files.first()),
        )
    }

    @Test
    fun `a TensorFold download url has no repo folder`() {
        val spec = ModelDownloadSpec("o/r", "c".repeat(40), listOf(ModelFileSpec("model.safetensors", 1L)))
        assertEquals("https://huggingface.co/o/r/resolve/${"c".repeat(40)}/model.safetensors", spec.fileUrl(spec.files.first()))
    }

    @Test
    fun `parses a llama_cpp entry and defaults the ubatch to eight`() {
        val entry = ModelCatalogue.parse(LlamaCppFixtures.catalogueJson()).models.single()
        assertEquals(InferenceBackend.LLAMACPP, entry.backend)
        assertEquals(LlamaCppSpec.DEFAULT_UBATCH, entry.llamaCpp!!.ubatch)
        assertEquals(MoePagerSpec(pool = 64, bias = 0.005, readers = 4, overlap = false), entry.llamaCpp!!.pager)
        assertEquals("Q2", entry.download!!.repoDir)
    }

    @Test
    fun `rejects a llama_cpp entry that is missing what a GGUF launch needs`() {
        val cases =
            mapOf(
                "files" to LlamaCppFixtures.catalogueJson(withFiles = false),
                "pager" to LlamaCppFixtures.catalogueJson(withPager = false),
                "resident_gib" to LlamaCppFixtures.catalogueJson(withResident = false),
                "model_file" to LlamaCppFixtures.catalogueJson(modelFile = "not-listed.gguf"),
                "ubatch" to LlamaCppFixtures.catalogueJson(extra = "\"ubatch\": 0"),
                "readers" to LlamaCppFixtures.catalogueJson(withPager = false, extra = "\"pager\": {\"pool\": 64, \"bias\": 0.005, \"readers\": 99}"),
                "bias" to LlamaCppFixtures.catalogueJson(withPager = false, extra = "\"pager\": {\"pool\": 64, \"bias\": 2, \"readers\": 4}"),
                "repo_dir" to LlamaCppFixtures.catalogueJson().replace("\"repo_dir\": \"Q2\"", "\"repo_dir\": \"a/b\""),
            )
        for ((what, json) in cases) {
            assertThrows(IllegalArgumentException::class.java, { ModelCatalogue.parse(json) }, "accepted a bad $what")
        }
    }

    @Test
    fun `the RAM gate checks a llama_cpp entry against its resident estimate, never its file size`() {
        val twelveGb = 11L * RamGate.BYTES_PER_GIB
        val freeGib = 7L * RamGate.BYTES_PER_GIB
        val gguf = LlamaCppFixtures.entry()
        assertTrue(RamGate.check(freeGib, twelveGb, gguf) is RamCheckResult.Proceed)
        // The same 21.79 GiB as a resident TensorFold model is still blocked, as before.
        assertTrue(RamGate.check(freeGib, twelveGb, LlamaCppFixtures.tensorFoldEntry(weightsGib = 21.79)) is RamCheckResult.Block)
        assertEquals(5.57, LlamaCppFixtures.tensorFoldEntry().ramGib, 0.0)
    }
}
