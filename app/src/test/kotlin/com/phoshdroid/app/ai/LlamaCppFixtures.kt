package com.phoshdroid.app.ai

import java.io.File

/** Shared llama.cpp catalogue fixtures for the backend tests. */
internal object LlamaCppFixtures {
    val repoRoot: File =
        generateSequence(File("").absoluteFile) { it.parentFile }
            .first { File(it, "app/src/main/assets/models.json").isFile }

    /** The launch file the guest script is tested against (docs/omarchy/tools/test_llamacpp_backend.py). */
    val goldenEngineFile: File = File(repoRoot, "docs/omarchy/tools/fixtures/ai-engine.golden")

    fun entry(
        pager: MoePagerSpec = MoePagerSpec(pool = 64, bias = 0.005, readers = 4, overlap = true),
        context: Int = 32768,
        ubatch: Int = 8,
        files: List<ModelFileSpec> =
            listOf(
                ModelFileSpec("Qwen4-Test-00001-of-00002.gguf", 1_000L),
                ModelFileSpec("Qwen4-Test-00002-of-00002.gguf", 500L),
            ),
    ): ModelEntry =
        ModelEntry(
            id = "qwen4-test",
            name = "Qwen4 Test",
            arch = "qwen4exp",
            weightsGib = 21.79,
            path = "Qwen4-Test-GGUF",
            status = ModelEntry.STATUS_UNTESTED,
            licence = "Apache-2.0",
            download = ModelDownloadSpec(repo = "owner/Qwen4-Test-GGUF", revision = "a".repeat(40), files = files, repoDir = "Q2"),
            backend = InferenceBackend.LLAMACPP,
            llamaCpp =
                LlamaCppSpec(
                    modelFile = files.first().path,
                    context = context,
                    ubatch = ubatch,
                    residentGib = 4.5,
                    pager = pager,
                ),
        )

    fun tensorFoldEntry(weightsGib: Double = 5.57): ModelEntry =
        ModelEntry(
            id = "tf",
            name = "TF",
            arch = "qwen35_hybrid",
            weightsGib = weightsGib,
            path = "TF-4bit",
            status = ModelEntry.STATUS_EXPECTED,
            licence = "Apache-2.0",
        )

    /** A models.json body with one llama.cpp entry; [extra] is spliced into the entry object. */
    fun catalogueJson(
        extra: String = "",
        withPager: Boolean = true,
        withResident: Boolean = true,
        modelFile: String = "A-00001-of-00002.gguf",
        withFiles: Boolean = true,
    ): String {
        val fields =
            buildList {
                add("\"id\": \"g\"")
                add("\"name\": \"G\"")
                add("\"arch\": \"qwen4exp\"")
                add("\"backend\": \"llamacpp\"")
                add("\"weights_gib\": 21.0")
                if (withResident) add("\"resident_gib\": 4.5")
                add("\"path\": \"G-GGUF\"")
                add("\"status\": \"untested\"")
                add("\"licence\": \"Apache-2.0\"")
                add("\"model_file\": \"$modelFile\"")
                add("\"context\": 32768")
                if (withPager) add("\"pager\": {\"pool\": 64, \"bias\": 0.005, \"readers\": 4}")
                if (withFiles) {
                    add("\"repo\": \"o/G-GGUF\"")
                    add("\"revision\": \"${"b".repeat(40)}\"")
                    add("\"repo_dir\": \"Q2\"")
                    add(
                        "\"files\": [{\"path\": \"A-00001-of-00002.gguf\", \"bytes\": 10}, " +
                            "{\"path\": \"A-00002-of-00002.gguf\", \"bytes\": 20}]",
                    )
                }
                if (extra.isNotEmpty()) add(extra)
            }
        return "{\"version\": 1, \"models\": [{" + fields.joinToString(", ") + "}]}"
    }
}
