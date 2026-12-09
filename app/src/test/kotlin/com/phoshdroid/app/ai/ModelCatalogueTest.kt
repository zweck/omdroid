package com.phoshdroid.app.ai

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.File

class ModelCatalogueTest {
    private val repoRoot: File =
        generateSequence(File("").absoluteFile) { it.parentFile }
            .first { File(it, "app/src/main/assets/models.json").isFile }

    private val bundledCatalogueFile: File = File(repoRoot, "app/src/main/assets/models.json")
    private val guestOverlayCatalogueFile: File = File(repoRoot, "rootfs/overlay/etc/phoshdroid/ai/models.json")

    @Test
    fun `parses the bundled models_json asset with the expected Qwen3_5 catalogue`() {
        val catalogue = bundledCatalogueFile.inputStream().use(ModelCatalogue::parse)

        assertEquals(1, catalogue.version)
        assertEquals(3, catalogue.models.size)

        val qwen2b = catalogue.models[0]
        assertEquals("qwen35-2b-mlx4", qwen2b.id)
        assertEquals("Qwen3.5-2B", qwen2b.name)
        assertEquals("qwen35_hybrid", qwen2b.arch)
        assertEquals(1.4, qwen2b.weightsGib, 0.0001)
        assertEquals("Qwen3.5-2B-MLX-4bit", qwen2b.path)
        assertEquals(ModelEntry.STATUS_EXPECTED, qwen2b.status)
        assertEquals("Apache-2.0", qwen2b.licence)

        val qwen9b = catalogue.models[1]
        assertEquals("qwen35-9b-mlx4", qwen9b.id)
        assertEquals("Qwen3.5-9B", qwen9b.name)
        assertEquals("qwen35_hybrid", qwen9b.arch)
        assertEquals(5.57, qwen9b.weightsGib, 0.0001)
        assertEquals("Qwen3.5-9B-MLX-4bit", qwen9b.path)
        assertEquals(ModelEntry.STATUS_VERIFIED_ADRENO_840, qwen9b.status)
        assertEquals("Apache-2.0", qwen9b.licence)


        val qwen4 = catalogue.models[2]
        assertEquals("qwen4-35b-a3b-iq2xxs-gguf", qwen4.id)
        assertEquals("qwen4exp", qwen4.arch)
        assertEquals(InferenceBackend.LLAMACPP, qwen4.backend)
        assertEquals(ModelEntry.STATUS_UNTESTED, qwen4.status)
        assertEquals("Apache-2.0", qwen4.licence)
        assertEquals(InferenceBackend.TENSORFOLD, qwen2b.backend)
        assertEquals(InferenceBackend.TENSORFOLD, qwen9b.backend)

        assertEquals(qwen2b, catalogue.defaultModel())
        assertEquals(qwen9b, catalogue.byId("qwen35-9b-mlx4"))
        assertEquals(qwen9b, catalogue.byPath("Qwen3.5-9B-MLX-4bit"))
        assertNull(catalogue.byId("missing"))
        assertEquals(
            listOf("qwen35-9b-mlx4"),
            catalogue.models.filter { it.status == ModelEntry.STATUS_VERIFIED_ADRENO_840 }.map { it.id },
        )
    }

    @Test
    fun `maps catalogue statuses to readable picker labels`() {
        val base =
            ModelEntry(
                id = "m",
                name = "M",
                arch = "a",
                weightsGib = 1.0,
                path = "M-4bit",
                status = ModelEntry.STATUS_VERIFIED_ADRENO_840,
                licence = "Apache-2.0",
            )
        assertEquals("Verified on Adreno 840", base.statusLabel())
        assertEquals("Expected", base.copy(status = ModelEntry.STATUS_EXPECTED).statusLabel())
        assertEquals("Untested", base.copy(status = ModelEntry.STATUS_UNTESTED).statusLabel())
        assertEquals("custom-tag", base.copy(status = "custom-tag").statusLabel())
    }

    @Test
    fun `rejects an unsupported catalogue version`() {
        val json = """{"version": 2, "models": []}"""
        assertThrows(IllegalArgumentException::class.java) { ModelCatalogue.parse(json) }
    }

    @Test
    fun `rejects entries with missing required fields`() {
        val missingLicence =
            """{"version": 1, "models": [{"id":"a","name":"A","arch":"q","weights_gib":1.0,"path":"A","status":"expected"}]}"""
        assertThrows(IllegalArgumentException::class.java) { ModelCatalogue.parse(missingLicence) }
    }

    @Test
    fun `rejects duplicate model ids`() {
        val duplicate =
            """
            {
              "version": 1,
              "models": [
                {"id":"dup","name":"A","arch":"q","weights_gib":1.0,"path":"A","status":"expected","licence":"MIT"},
                {"id":"dup","name":"B","arch":"q","weights_gib":2.0,"path":"B","status":"expected","licence":"MIT"}
              ]
            }
            """.trimIndent()
        assertThrows(IllegalArgumentException::class.java) { ModelCatalogue.parse(duplicate) }
    }

    @Test
    fun `rejects path traversal or directory separators in model path`() {
        for (badPath in listOf("../escape", "sub/dir", "..", ".", "a\\b")) {
            val escaped = badPath.replace("\\", "\\\\")
            val json =
                """{"version": 1, "models": [{"id":"a","name":"A","arch":"q","weights_gib":1.0,"path":"$escaped","status":"expected","licence":"MIT"}]}"""
            assertThrows(IllegalArgumentException::class.java, { ModelCatalogue.parse(json) }, "path=$badPath")
        }
    }

    @Test
    fun `rejects zero or negative model weight size`() {
        val zero =
            """{"version": 1, "models": [{"id":"a","name":"A","arch":"q","weights_gib":0,"path":"A","status":"expected","licence":"MIT"}]}"""
        val negative =
            """{"version": 1, "models": [{"id":"a","name":"A","arch":"q","weights_gib":-1.2,"path":"A","status":"expected","licence":"MIT"}]}"""
        assertThrows(IllegalArgumentException::class.java) { ModelCatalogue.parse(zero) }
        assertThrows(IllegalArgumentException::class.java) { ModelCatalogue.parse(negative) }
    }

    @Test
    fun `rejects malformed JSON`() {
        assertThrows(IllegalArgumentException::class.java) { ModelCatalogue.parse("{not-json") }
        assertThrows(IllegalArgumentException::class.java) { ModelCatalogue.parse("[]") }
        assertThrows(IllegalArgumentException::class.java) { ModelCatalogue.parse("""{"version":1,"models":[]} trailing""") }
    }

    @Test
    fun `bundled 2B and 9B file lists match pinned repos, revisions, sha256s and exact byte totals`() {
        val catalogue = bundledCatalogueFile.inputStream().use(ModelCatalogue::parse)

        val qwen2b = assertNotNull(catalogue.byId("qwen35-2b-mlx4")).let { catalogue.byId("qwen35-2b-mlx4")!! }
        val spec2b = qwen2b.download!!
        assertEquals("lmstudio-community/Qwen3.5-2B-MLX-4bit", spec2b.repo)
        assertEquals("d6e65f9fd475d078d015ee4aa3f26d683b2f1c1a", spec2b.revision)
        assertEquals(10, spec2b.files.size)
        assertEquals(1_749_087_341L, spec2b.totalBytes)
        assertEquals(1_749_087_341L, qwen2b.totalDownloadBytes)
        assertEquals(
            "2d54703779c249825cba892709acf7afd332f21092426be5ad16a8cdece57e74",
            spec2b.files.first { it.path == "model.safetensors" }.sha256,
        )
        assertEquals(
            "06b9509352d2af50381ab2247e083b80d32d5c0aba91c272ca9ff729b6a0e523",
            spec2b.files.first { it.path == "tokenizer.json" }.sha256,
        )
        assertEquals(
            "https://huggingface.co/lmstudio-community/Qwen3.5-2B-MLX-4bit/resolve/d6e65f9fd475d078d015ee4aa3f26d683b2f1c1a/config.json",
            spec2b.fileUrl(spec2b.files.first { it.path == "config.json" }),
        )
        assertFalse(spec2b.files.any { it.path == "README.md" || it.path == ".gitattributes" })

        val qwen9b = catalogue.byId("qwen35-9b-mlx4")!!
        val spec9b = qwen9b.download!!
        assertEquals("lmstudio-community/Qwen3.5-9B-MLX-4bit", spec9b.repo)
        assertEquals("b455506b0f574c74616dbcd56879bde38fafcff3", spec9b.revision)
        assertEquals(11, spec9b.files.size)
        assertEquals(5_977_078_858L, spec9b.totalBytes)
        assertEquals(5_977_078_858L, qwen9b.totalDownloadBytes)
        assertEquals(
            "973cc1efdedb4d327993fb9c27865f0bcfd9015897d5f0ca9ffb6cda6a0768e5",
            spec9b.files.first { it.path == "model-00001-of-00002.safetensors" }.sha256,
        )
        assertEquals(
            "597dae0ed72b60acc07382e8ea0cdb9509c54128e07b0eaa9cf4996373d5ca7d",
            spec9b.files.first { it.path == "model-00002-of-00002.safetensors" }.sha256,
        )
        assertEquals(
            "06b9509352d2af50381ab2247e083b80d32d5c0aba91c272ca9ff729b6a0e523",
            spec9b.files.first { it.path == "tokenizer.json" }.sha256,
        )
        assertFalse(spec9b.files.any { it.path == "README.md" || it.path == ".gitattributes" })
    }

    @Test
    fun `shared fields in app models_json stay consistent with guest overlay models_json`() {
        val appCat = bundledCatalogueFile.inputStream().use(ModelCatalogue::parse)
        val guestCat = guestOverlayCatalogueFile.inputStream().use(ModelCatalogue::parse)

        assertEquals(guestCat.version, appCat.version)
        assertEquals(guestCat.models.size, appCat.models.size)
        for (guest in guestCat.models) {
            val app = appCat.byId(guest.id)
            assertNotNull(app, "Missing ${guest.id} in app models.json")
            assertEquals(guest.name, app!!.name)
            assertEquals(guest.arch, app.arch)
            assertEquals(guest.weightsGib, app.weightsGib, 0.0001)
            assertEquals(guest.path, app.path)
            assertEquals(guest.status, app.status)
            assertEquals(guest.licence, app.licence)
            // The llama.cpp launch fields ARE the engine's `-c`, `-ub` and pager environment: a
            // divergence here starts llama-server with a different window than the host believes
            // it configured, and nothing else in either build would notice.
            assertEquals(guest.backend, app.backend, "backend differs for ${guest.id}")
            assertEquals(guest.llamaCpp, app.llamaCpp, "llama.cpp launch fields differ for ${guest.id}")
        }
    }

    @Test
    fun `the shipped catalogue decides the engine context and the guest copy carries it`() {
        val appCatalogue = bundledCatalogueFile.inputStream().use(ModelCatalogue::parse)
        val guestCatalogue = guestOverlayCatalogueFile.inputStream().use(ModelCatalogue::parse)
        val entry = appCatalogue.byId("qwen4-35b-a3b-iq2xxs-gguf")!!
        val context = LlamaServerLaunch.build(entry, 41_234, ThreadPlan(4)).args.let { it[it.indexOf("-c") + 1] }

        // `-c` is rendered from the catalogue, never from a constant in the launch builder.
        assertEquals(entry.llamaCpp!!.context.toString(), context)
        assertEquals(32768, context.toInt())
        // The guest engine reads the overlay copy (prefix_state_key.py pins the model from it), so the
        // value it is launched with must be the value that copy declares.
        assertEquals(context.toInt(), guestCatalogue.byId(entry.id)!!.llamaCpp!!.context)
    }

    @Test
    fun `rejects invalid sha256 digests in catalogue file entries`() {
        val badDigests =
            listOf(
                "",
                "short",
                "973CC1EFDEDB4D327993FB9C27865F0BCFD9015897D5F0CA9FFB6CDA6A0768E5", // uppercase
                "zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz", // non-hex
                "973cc1efdedb4d327993fb9c27865f0bcfd9015897d5f0ca9ffb6cda6a0768e500", // 66 chars
            )
        for (digest in badDigests) {
            val json =
                """
                {
                  "version": 1,
                  "models": [{
                    "id": "m",
                    "name": "M",
                    "arch": "q",
                    "weights_gib": 1.0,
                    "path": "M-4bit",
                    "status": "expected",
                    "licence": "Apache-2.0",
                    "repo": "org/model",
                    "revision": "d6e65f9fd475d078d015ee4aa3f26d683b2f1c1a",
                    "files": [{"path": "model.safetensors", "bytes": 100, "sha256": "$digest"}]
                  }]
                }
                """.trimIndent()
            assertThrows(IllegalArgumentException::class.java, { ModelCatalogue.parse(json) }, "digest=$digest")
        }
        assertTrue(ModelCatalogue.isValidSha256("973cc1efdedb4d327993fb9c27865f0bcfd9015897d5f0ca9ffb6cda6a0768e5"))
    }

    @Test
    fun `rejects invalid download repo, revision, duplicate file paths or non-positive bytes`() {
        val cases =
            listOf(
                // Missing slash in repo
                """{"id":"m","name":"M","arch":"q","weights_gib":1.0,"path":"M","status":"expected","licence":"MIT","repo":"noslash","revision":"d6e65f9fd475d078d015ee4aa3f26d683b2f1c1a","files":[{"path":"a","bytes":10}]}""",
                // Too-short revision
                """{"id":"m","name":"M","arch":"q","weights_gib":1.0,"path":"M","status":"expected","licence":"MIT","repo":"org/m","revision":"abc","files":[{"path":"a","bytes":10}]}""",
                // Empty files array
                """{"id":"m","name":"M","arch":"q","weights_gib":1.0,"path":"M","status":"expected","licence":"MIT","repo":"org/m","revision":"d6e65f9fd475d078d015ee4aa3f26d683b2f1c1a","files":[]}""",
                // Duplicate file path
                """{"id":"m","name":"M","arch":"q","weights_gib":1.0,"path":"M","status":"expected","licence":"MIT","repo":"org/m","revision":"d6e65f9fd475d078d015ee4aa3f26d683b2f1c1a","files":[{"path":"a","bytes":10},{"path":"a","bytes":10}]}""",
                // File path traversal
                """{"id":"m","name":"M","arch":"q","weights_gib":1.0,"path":"M","status":"expected","licence":"MIT","repo":"org/m","revision":"d6e65f9fd475d078d015ee4aa3f26d683b2f1c1a","files":[{"path":"../escape","bytes":10}]}""",
                // Zero bytes
                """{"id":"m","name":"M","arch":"q","weights_gib":1.0,"path":"M","status":"expected","licence":"MIT","repo":"org/m","revision":"d6e65f9fd475d078d015ee4aa3f26d683b2f1c1a","files":[{"path":"a","bytes":0}]}""",
                // Fractional bytes
                """{"id":"m","name":"M","arch":"q","weights_gib":1.0,"path":"M","status":"expected","licence":"MIT","repo":"org/m","revision":"d6e65f9fd475d078d015ee4aa3f26d683b2f1c1a","files":[{"path":"a","bytes":12.5}]}""",
            )
        for (entry in cases) {
            val json = """{"version": 1, "models": [$entry]}"""
            assertThrows(IllegalArgumentException::class.java, { ModelCatalogue.parse(json) }, "entry=$entry")
        }
    }
}
