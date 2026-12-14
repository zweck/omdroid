package com.phoshdroid.app.ai

import java.io.InputStream

/** One pinned file belonging to a downloadable model checkpoint. */
data class ModelFileSpec(
    val path: String,
    val bytes: Long,
    val sha256: String? = null,
)

/** Pinned Hugging Face source and exact file manifest for a downloadable model. */
data class ModelDownloadSpec(
    val repo: String,
    val revision: String,
    val files: List<ModelFileSpec>,
    /** A folder inside the repo holding [files] (`repo_dir`): GGUF repos keep one quant per folder. */
    val repoDir: String? = null,
) {
    val totalBytes: Long = files.sumOf { it.bytes }

    fun fileUrl(file: ModelFileSpec, baseUrl: String = HUGGINGFACE_BASE_URL): String =
        "${baseUrl.trimEnd('/')}/$repo/resolve/$revision/${repoDir?.let { "$it/" } ?: ""}${file.path}"

    companion object {
        const val HUGGINGFACE_BASE_URL = "https://huggingface.co"
    }
}

/**
 * One selectable checkpoint from `models.json`.
 *
 * [status] is never fabricated: `verified-adreno840` is reserved for checkpoints measured
 * end-to-end on the target GPU (Qwen3.5-9B at 4.1 tok/s decode and 5.24 GiB peak RSS).
 */
data class ModelEntry(
    val id: String,
    val name: String,
    val arch: String,
    val weightsGib: Double,
    val path: String,
    val status: String,
    val licence: String,
    val download: ModelDownloadSpec? = null,
    /** The engine that serves this entry (`backend`); absent in `models.json` means TensorFold. */
    val backend: InferenceBackend = InferenceBackend.TENSORFOLD,
    /** The llama.cpp launch fields, present exactly when [backend] is [InferenceBackend.LLAMACPP]. */
    val llamaCpp: LlamaCppSpec? = null,
) {
    /** Exact total download size in bytes when [download] is present, else `0`. */
    val totalDownloadBytes: Long get() = download?.totalBytes ?: 0L

    /**
     * GiB the RAM gate checks. TensorFold holds its weights in memory, so it is [weightsGib]; llama.cpp
     * pages experts from flash, so it is the resident estimate, never the (larger than RAM) file size.
     */
    val ramGib: Double get() = llamaCpp?.residentGib ?: weightsGib

    /** Readable status label for the picker row. */
    fun statusLabel(): String =
        when (status) {
            STATUS_VERIFIED_ADRENO_840 -> "Проверена на Adreno 840"
            STATUS_EXPECTED -> "Ожидается"
            STATUS_UNTESTED -> "Не проверена"
            else -> status
        }

    companion object {
        const val STATUS_VERIFIED_ADRENO_840 = "verified-adreno840"
        const val STATUS_EXPECTED = "expected"
        const val STATUS_UNTESTED = "untested"
    }
}

/**
 * The TensorFold model catalogue shipped in `assets/models.json`.
 *
 * Parsed with a self-contained pure-Kotlin JSON reader so JVM unit tests run directly on JUnit 5
 * without Android's stubbed `org.json` or Robolectric.
 */
data class ModelCatalogue(
    val version: Int,
    val models: List<ModelEntry>,
) {
    fun byId(id: String): ModelEntry? = models.firstOrNull { it.id == id }

    fun byPath(path: String): ModelEntry? = models.firstOrNull { it.path == path }

    fun defaultModel(): ModelEntry? = models.firstOrNull()

    companion object {
        const val ASSET_NAME = "models.json"
        const val SUPPORTED_VERSION = 1

        fun parse(stream: InputStream): ModelCatalogue =
            parse(stream.bufferedReader(Charsets.UTF_8).readText())

        fun parse(json: String): ModelCatalogue {
            val root =
                MiniJson.parse(json) as? Map<*, *>
                    ?: throw IllegalArgumentException("Model catalogue root must be a JSON object")

            val rawVersion =
                root["version"] as? Number
                    ?: throw IllegalArgumentException("Model catalogue is missing integer 'version'")
            val version = rawVersion.toInt()
            require(rawVersion.toDouble() == version.toDouble()) {
                "Model catalogue 'version' must be an integer"
            }
            require(version == SUPPORTED_VERSION) {
                "Unsupported model catalogue version: $version (expected $SUPPORTED_VERSION)"
            }

            val rawModels =
                root["models"] as? List<*>
                    ?: throw IllegalArgumentException("Model catalogue is missing 'models' array")

            val seenIds = mutableSetOf<String>()
            val models =
                rawModels.mapIndexed { index, item ->
                    val obj =
                        item as? Map<*, *>
                            ?: throw IllegalArgumentException("Model entry $index must be a JSON object")
                    val id = requireNonBlankString(obj, "id", index)
                    require(seenIds.add(id)) { "Duplicate model id '$id'" }
                    val name = requireNonBlankString(obj, "name", index)
                    val arch = requireNonBlankString(obj, "arch", index)
                    val weightsGib = requirePositiveNumber(obj, "weights_gib", index)
                    val path = requireNonBlankString(obj, "path", index)
                    require(isValidModelDirName(path)) {
                        "Model entry $index has invalid path '$path' (must be a single directory name)"
                    }
                    val status = requireNonBlankString(obj, "status", index)
                    val licence = requireNonBlankString(obj, "licence", index)
                    val download = parseDownloadSpec(obj, index)
                    val backend = parseBackend(obj, index)
                    val llamaCpp =
                        if (backend == InferenceBackend.LLAMACPP) parseLlamaCppSpec(obj, index, download) else null
                    ModelEntry(
                        id = id,
                        name = name,
                        arch = arch,
                        weightsGib = weightsGib,
                        path = path,
                        status = status,
                        licence = licence,
                        download = download,
                        backend = backend,
                        llamaCpp = llamaCpp,
                    )
                }

            return ModelCatalogue(version = version, models = models)
        }

        private fun parseDownloadSpec(
            obj: Map<*, *>,
            modelIndex: Int,
        ): ModelDownloadSpec? {
            val hasRepo = obj.containsKey("repo")
            val hasRev = obj.containsKey("revision")
            val hasFiles = obj.containsKey("files")
            if (!hasRepo && !hasRev && !hasFiles) return null

            val repo = requireNonBlankString(obj, "repo", modelIndex)
            require(isValidRepoId(repo)) {
                "Model entry $modelIndex has invalid repo '$repo' (expected owner/name)"
            }
            val revision = requireNonBlankString(obj, "revision", modelIndex)
            require(isValidRevision(revision)) {
                "Model entry $modelIndex has invalid revision '$revision'"
            }
            val rawFiles =
                obj["files"] as? List<*>
                    ?: throw IllegalArgumentException("Model entry $modelIndex is missing 'files' array")
            require(rawFiles.isNotEmpty()) {
                "Model entry $modelIndex 'files' array must not be empty"
            }

            val seenPaths = mutableSetOf<String>()
            val files =
                rawFiles.mapIndexed { fileIndex, raw ->
                    val fObj =
                        raw as? Map<*, *>
                            ?: throw IllegalArgumentException("Model entry $modelIndex file $fileIndex must be a JSON object")
                    val filePath =
                        fObj["path"] as? String
                            ?: throw IllegalArgumentException("Model entry $modelIndex file $fileIndex is missing string 'path'")
                    require(isValidModelDirName(filePath)) {
                        "Model entry $modelIndex file $fileIndex has invalid path '$filePath'"
                    }
                    require(seenPaths.add(filePath)) {
                        "Model entry $modelIndex has duplicate file path '$filePath'"
                    }
                    val rawBytes =
                        fObj["bytes"] as? Number
                            ?: throw IllegalArgumentException("Model entry $modelIndex file $fileIndex is missing integer 'bytes'")
                    val bytes = rawBytes.toLong()
                    require(rawBytes is Long && bytes > 0L) {
                        "Model entry $modelIndex file $fileIndex 'bytes' must be a positive integer (got $rawBytes)"
                    }
                    val rawSha = fObj["sha256"]
                    val sha256 =
                        if (rawSha == null) {
                            null
                        } else {
                            val str =
                                rawSha as? String
                                    ?: throw IllegalArgumentException("Model entry $modelIndex file $fileIndex 'sha256' must be a string")
                            require(isValidSha256(str)) {
                                "Model entry $modelIndex file $fileIndex has invalid sha256 '$str'"
                            }
                            str
                        }
                    ModelFileSpec(path = filePath, bytes = bytes, sha256 = sha256)
                }

            val rawRepoDir = obj["repo_dir"]
            val repoDir =
                if (rawRepoDir == null) {
                    null
                } else {
                    val dir =
                        rawRepoDir as? String
                            ?: throw IllegalArgumentException("Model entry $modelIndex 'repo_dir' must be a string")
                    require(isValidModelDirName(dir)) {
                        "Model entry $modelIndex has invalid repo_dir '$dir' (must be a single folder name)"
                    }
                    dir
                }

            return ModelDownloadSpec(repo = repo, revision = revision, files = files, repoDir = repoDir)
        }

        private fun parseBackend(
            obj: Map<*, *>,
            index: Int,
        ): InferenceBackend {
            val raw = obj["backend"] ?: return InferenceBackend.TENSORFOLD
            val name =
                raw as? String
                    ?: throw IllegalArgumentException("Model entry $index 'backend' must be a string")
            return try {
                InferenceBackend.fromCatalogue(name)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("Model entry $index has ${e.message}")
            }
        }

        /**
         * The fields a GGUF needs. Its `files` are required, because whether the entry can run is decided
         * by those files being on disk, and `resident_gib` is required, because the RAM gate must never
         * see the file size of a model that is larger than RAM by design.
         */
        private fun parseLlamaCppSpec(
            obj: Map<*, *>,
            index: Int,
            download: ModelDownloadSpec?,
        ): LlamaCppSpec {
            val files =
                download?.files
                    ?: throw IllegalArgumentException(
                        "Model entry $index (backend llamacpp) needs 'repo', 'revision' and 'files'",
                    )
            val modelFile = requireNonBlankString(obj, "model_file", index)
            require(modelFile.endsWith(".gguf") && files.any { it.path == modelFile }) {
                "Model entry $index 'model_file' must name one of its .gguf 'files' (got '$modelFile')"
            }
            val context = requireIntInRange(obj, "context", "context", index, LlamaCppSpec.MAX_CONTEXT)
            val ubatch =
                if (obj["ubatch"] == null) {
                    LlamaCppSpec.DEFAULT_UBATCH
                } else {
                    requireIntInRange(obj, "ubatch", "ubatch", index, LlamaCppSpec.MAX_UBATCH)
                }
            val residentGib = requirePositiveNumber(obj, "resident_gib", index)
            val pagerObj =
                obj["pager"] as? Map<*, *>
                    ?: throw IllegalArgumentException("Model entry $index (backend llamacpp) is missing object 'pager'")
            val pool = requireIntInRange(pagerObj, "pool", "pager.pool", index, Int.MAX_VALUE)
            val readers = requireIntInRange(pagerObj, "readers", "pager.readers", index, LlamaCppSpec.MAX_READERS)
            val bias =
                (pagerObj["bias"] as? Number)?.toDouble()
                    ?: throw IllegalArgumentException("Model entry $index is missing number 'pager.bias'")
            require(bias.isFinite() && bias >= 0.0 && bias <= 1.0) {
                "Model entry $index 'pager.bias' must be a number from 0 to 1 (got $bias)"
            }
            val rawOverlap = pagerObj["overlap"]
            val overlap =
                if (rawOverlap == null) {
                    false
                } else {
                    rawOverlap as? Boolean
                        ?: throw IllegalArgumentException("Model entry $index 'pager.overlap' must be true or false")
                }
            return LlamaCppSpec(
                modelFile = modelFile,
                context = context,
                ubatch = ubatch,
                residentGib = residentGib,
                pager = MoePagerSpec(pool = pool, bias = bias, readers = readers, overlap = overlap),
            )
        }

        private fun requireIntInRange(
            obj: Map<*, *>,
            field: String,
            label: String,
            index: Int,
            max: Int,
        ): Int {
            val raw =
                obj[field] as? Number
                    ?: throw IllegalArgumentException("Model entry $index is missing integer '$label'")
            require(raw is Long && raw in 1L..max.toLong()) {
                "Model entry $index '$label' must be an integer from 1 to $max (got $raw)"
            }
            return raw.toInt()
        }

        internal fun isValidModelDirName(name: String): Boolean =
            name.isNotEmpty() &&
                name != "." &&
                name != ".." &&
                name.none { it == '/' || it == '\\' || it.code < 0x20 || it.code == 0x7f }

        internal fun isValidRepoId(repo: String): Boolean {
            val parts = repo.split('/')
            if (parts.size != 2) return false
            return parts.all { part ->
                part.isNotEmpty() &&
                    part != "." &&
                    part != ".." &&
                    part.none { it.isWhitespace() || it == '\\' || it.code < 0x20 || it.code == 0x7f }
            }
        }

        internal fun isValidRevision(revision: String): Boolean {
            if (revision.length != 40) return false
            for (i in 0 until 40) {
                val c = revision[i]
                if (c !in '0'..'9' && c !in 'a'..'f') return false
            }
            return true
        }

        internal fun isValidSha256(value: String): Boolean {
            if (value.length != 64) return false
            for (i in 0 until 64) {
                val c = value[i]
                if (c !in '0'..'9' && c !in 'a'..'f') return false
            }
            return true
        }

        private fun requireNonBlankString(
            obj: Map<*, *>,
            field: String,
            index: Int,
        ): String {
            val value =
                obj[field] as? String
                    ?: throw IllegalArgumentException("Model entry $index is missing string '$field'")
            require(value.isNotBlank()) { "Model entry $index has blank '$field'" }
            return value
        }

        private fun requirePositiveNumber(
            obj: Map<*, *>,
            field: String,
            index: Int,
        ): Double {
            val value =
                (obj[field] as? Number)?.toDouble()
                    ?: throw IllegalArgumentException("Model entry $index is missing number '$field'")
            require(value.isFinite() && value > 0.0) {
                "Model entry $index '$field' must be a positive finite number (got $value)"
            }
            return value
        }
    }
}

/**
 * Minimal RFC 8259 JSON parser returning standard Kotlin types (`Map<String, Any?>`, `List<Any?>`,
 * `String`, `Double`, `Long`, `Boolean`, `null`).
 */
internal object MiniJson {
    fun parse(input: String): Any? {
        val reader = Reader(input)
        val value = reader.readValue()
        reader.skipWhitespace()
        if (!reader.eof()) {
            throw IllegalArgumentException("Unexpected trailing character at index ${reader.pos}")
        }
        return value
    }

    private class Reader(private val s: String) {
        var pos = 0

        fun eof(): Boolean = pos >= s.length

        fun skipWhitespace() {
            while (pos < s.length && s[pos] in " \t\r\n") pos++
        }

        fun readValue(): Any? {
            skipWhitespace()
            if (eof()) throw IllegalArgumentException("Unexpected end of JSON input")
            return when (val c = s[pos]) {
                '{' -> readObject()
                '[' -> readArray()
                '"' -> readString()
                't' -> readLiteral("true", true)
                'f' -> readLiteral("false", false)
                'n' -> readLiteral("null", null)
                '-', in '0'..'9' -> readNumber()
                else -> throw IllegalArgumentException("Unexpected character '$c' at index $pos")
            }
        }

        private fun readObject(): Map<String, Any?> {
            expect('{')
            skipWhitespace()
            val map = LinkedHashMap<String, Any?>()
            if (!eof() && s[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (eof() || s[pos] != '"') {
                    throw IllegalArgumentException("Expected object key string at index $pos")
                }
                val key = readString()
                skipWhitespace()
                expect(':')
                val value = readValue()
                map[key] = value
                skipWhitespace()
                if (eof()) throw IllegalArgumentException("Unterminated JSON object")
                when (s[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw IllegalArgumentException("Expected ',' or '}' at index $pos")
                }
            }
        }

        private fun readArray(): List<Any?> {
            expect('[')
            skipWhitespace()
            val list = ArrayList<Any?>()
            if (!eof() && s[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list.add(readValue())
                skipWhitespace()
                if (eof()) throw IllegalArgumentException("Unterminated JSON array")
                when (s[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw IllegalArgumentException("Expected ',' or ']' at index $pos")
                }
            }
        }

        private fun readString(): String {
            expect('"')
            val out = StringBuilder()
            while (pos < s.length) {
                val c = s[pos++]
                when {
                    c == '"' -> return out.toString()
                    c == '\\' -> {
                        if (eof()) throw IllegalArgumentException("Unterminated escape in string")
                        when (val esc = s[pos++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) {
                                    throw IllegalArgumentException("Incomplete unicode escape at index $pos")
                                }
                                val hex = s.substring(pos, pos + 4)
                                val code =
                                    hex.toIntOrNull(16)
                                        ?: throw IllegalArgumentException("Invalid unicode escape '\\u$hex'")
                                out.append(code.toChar())
                                pos += 4
                            }
                            else -> throw IllegalArgumentException("Invalid escape '\\$esc' at index ${pos - 1}")
                        }
                    }
                    c.code < 0x20 -> throw IllegalArgumentException("Unescaped control character in string")
                    else -> out.append(c)
                }
            }
            throw IllegalArgumentException("Unterminated JSON string")
        }

        private fun readNumber(): Number {
            val start = pos
            if (s[pos] == '-') pos++
            if (eof()) throw IllegalArgumentException("Incomplete number at index $start")
            if (s[pos] == '0') {
                pos++
            } else if (s[pos] in '1'..'9') {
                while (pos < s.length && s[pos] in '0'..'9') pos++
            } else {
                throw IllegalArgumentException("Invalid number at index $start")
            }
            var isFloat = false
            if (pos < s.length && s[pos] == '.') {
                isFloat = true
                pos++
                val fracStart = pos
                while (pos < s.length && s[pos] in '0'..'9') pos++
                if (pos == fracStart) throw IllegalArgumentException("Missing fraction digits at index $start")
            }
            if (pos < s.length && (s[pos] == 'e' || s[pos] == 'E')) {
                isFloat = true
                pos++
                if (pos < s.length && (s[pos] == '+' || s[pos] == '-')) pos++
                val expStart = pos
                while (pos < s.length && s[pos] in '0'..'9') pos++
                if (pos == expStart) throw IllegalArgumentException("Missing exponent digits at index $start")
            }
            val token = s.substring(start, pos)
            return if (isFloat) {
                token.toDouble()
            } else {
                token.toLongOrNull() ?: token.toDouble()
            }
        }

        private fun readLiteral(expected: String, value: Any?): Any? {
            if (!s.startsWith(expected, pos)) {
                throw IllegalArgumentException("Unexpected token at index $pos")
            }
            pos += expected.length
            return value
        }

        private fun expect(ch: Char) {
            if (eof() || s[pos] != ch) {
                throw IllegalArgumentException("Expected '$ch' at index $pos")
            }
            pos++
        }
    }
}
