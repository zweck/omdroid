package com.phoshdroid.app.ai

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/** Resolves public Hugging Face repositories to a pinned GGUF manifest. */
object HuggingFaceGgufImporter {
    data class Result(val entry: ModelEntry, val alternatives: List<ModelEntry>)

    fun inspect(repositoryUrl: String, displayName: String): Result {
        val repo = repositoryId(repositoryUrl)
        val connection = (URL("https://huggingface.co/api/models/$repo?blobs=true").openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 30_000
            setRequestProperty("User-Agent", "EDM-LLM/1.0")
        }
        try {
            val code = connection.responseCode
            if (code !in 200..299) throw IllegalArgumentException(
                when (code) {
                    401, 403 -> "Репозиторий закрытый или требует авторизации Hugging Face."
                    404 -> "Репозиторий Hugging Face не найден."
                    else -> "Hugging Face вернул HTTP $code."
                },
            )
            val root = JSONObject(connection.inputStream.bufferedReader().use { it.readText() })
            val revision = root.optString("sha")
            require(revision.matches(Regex("[0-9a-f]{40}"))) { "Не удалось определить точную ревизию модели." }
            val siblings = root.optJSONArray("siblings") ?: throw IllegalArgumentException("В репозитории нет списка файлов.")
            val ggufs = mutableListOf<Pair<String, Long>>()
            val hashes = mutableMapOf<String, String>()
            for (i in 0 until siblings.length()) {
                val file = siblings.optJSONObject(i) ?: continue
                val name = file.optString("rfilename")
                if (!name.endsWith(".gguf", true)) continue
                val size = file.optLong("size", 0L)
                if (size <= 0L) continue
                ggufs += name to size
                val sha = file.optJSONObject("lfs")?.optString("sha256").orEmpty()
                if (sha.matches(Regex("[0-9a-fA-F]{64}"))) hashes[name] = sha.lowercase(Locale.ROOT)
            }
            require(ggufs.isNotEmpty()) { "В репозитории не найдено GGUF-файлов. Сейчас поддерживается импорт GGUF для llama.cpp." }
            val rootGgufs = ggufs.filter { !it.first.contains("/") && !it.first.contains("\\") }
            require(rootGgufs.isNotEmpty()) { "GGUF найден, но файлы лежат во вложенных папках. Сейчас импорт поддерживает GGUF в корне репозитория." }
            val groups = groupShards(rootGgufs)
            val alternatives = groups.map { group ->
                buildEntry(repo, revision, displayName, group, hashes, root.optString("license", "Не указана"))
            }
            return Result(alternatives.first(), alternatives)
        } finally {
            connection.disconnect()
        }
    }

    private fun repositoryId(value: String): String {
        val trimmed = value.trim().trimEnd('/')
        val repo = when {
            trimmed.startsWith("https://huggingface.co/") -> trimmed.removePrefix("https://huggingface.co/").substringBefore('/')
                .let { owner -> owner + "/" + trimmed.removePrefix("https://huggingface.co/").substringAfter('/', "").substringBefore('/') }
            trimmed.startsWith("http://") || trimmed.startsWith("https://") -> throw IllegalArgumentException("Укажи ссылку именно на huggingface.co.")
            else -> trimmed
        }.removeSuffix(".git")
        require(repo.matches(Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+"))) { "Ссылка должна вести на репозиторий вида huggingface.co/автор/модель." }
        return repo
    }

    private fun groupShards(files: List<Pair<String, Long>>): List<List<Pair<String, Long>>> {
        val sorted = files.sortedBy { it.first }
        val shardRegex = Regex("^(.*)-([0-9]{5})-of-([0-9]{5})\\.gguf$", RegexOption.IGNORE_CASE)
        val shardGroups = sorted.filter { shardRegex.matches(it.first) }.groupBy { shardRegex.matchEntire(it.first)!!.groupValues[1] }
        val result = mutableListOf<List<Pair<String, Long>>>()
        for ((_, group) in shardGroups) {
            val match = shardRegex.matchEntire(group.first().first)!!
            val expected = match.groupValues[3].toInt()
            if (group.size == expected && group.mapNotNull { shardRegex.matchEntire(it.first)?.groupValues?.get(2)?.toIntOrNull() }.sorted() == (1..expected).toList()) {
                result += group.sortedBy { it.first }
            }
        }
        val shardedNames = result.flatten().map { it.first }.toSet()
        sorted.filter { it.first !in shardedNames && !shardRegex.matches(it.first) }.forEach { result += listOf(it) }
        return result.sortedByDescending { group -> group.sumOf { it.second } }
    }

    private fun buildEntry(
        repo: String, revision: String, name: String, group: List<Pair<String, Long>>,
        hashes: Map<String, String>, licence: String,
    ): ModelEntry {
        val first = group.first().first
        val quant = first.substringAfterLast('/').removeSuffix(".gguf")
        val id = "hf-" + (repo + "-" + quant).lowercase(Locale.ROOT).replace(Regex("[^a-z0-9]+"), "-").trim('-').take(80)
        val path = id
        val total = group.sumOf { it.second }
        val gib = total.toDouble() / (1024.0 * 1024 * 1024)
        val files = group.map { (file, bytes) -> ModelFileSpec(file, bytes, hashes[file]) }
        val entryName = if (name.isBlank()) "$repo · $quant" else if (group.size > 1) "$name · $quant" else name
        return ModelEntry(
            id = id, name = entryName, arch = "GGUF / llama.cpp", weightsGib = gib,
            path = path, status = ModelEntry.STATUS_UNTESTED, licence = licence,
            download = ModelDownloadSpec(repo, revision, files),
            backend = InferenceBackend.LLAMACPP,
            llamaCpp = LlamaCppSpec(
                modelFile = first, context = 4096, ubatch = LlamaCppSpec.DEFAULT_UBATCH,
                residentGib = gib,
                pager = MoePagerSpec(pool = 64, bias = 0.005, readers = 4, overlap = true),
            ),
        )
    }
}
