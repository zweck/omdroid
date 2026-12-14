package com.phoshdroid.app.ai

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Persists user-added Hugging Face GGUF entries alongside the APK catalogue. */
object ModelCatalogueStore {
    private const val PREFS = "edm_model_catalogue"
    private const val KEY_CUSTOM = "custom_models"

    fun load(context: Context): ModelCatalogue {
        val base = context.assets.open(ModelCatalogue.ASSET_NAME).use(ModelCatalogue::parse)
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_CUSTOM, "[]") ?: "[]"
        val custom = JSONArray(raw)
        val entries = base.models.toMutableList()
        for (i in 0 until custom.length()) {
            val item = custom.optJSONObject(i) ?: continue
            runCatching { ModelCatalogue.parse("""{"version":1,"models":[${item}] }""").models.first() }
                .getOrNull()?.let { entry -> if (entries.none { it.id == entry.id }) entries.add(entry) }
        }
        return base.copy(models = entries)
    }

    fun add(context: Context, entry: ModelEntry) {
        require(entry.backend == InferenceBackend.LLAMACPP && entry.download != null && entry.llamaCpp != null)
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val list = JSONArray(prefs.getString(KEY_CUSTOM, "[]") ?: "[]")
        for (i in 0 until list.length()) {
            if (list.optJSONObject(i)?.optString("id") == entry.id) return
        }
        val model = JSONObject()
            .put("id", entry.id)
            .put("name", entry.name)
            .put("arch", entry.arch)
            .put("weights_gib", entry.weightsGib)
            .put("resident_gib", entry.llamaCpp.residentGib)
            .put("path", entry.path)
            .put("status", ModelEntry.STATUS_UNTESTED)
            .put("licence", entry.licence)
            .put("backend", InferenceBackend.LLAMACPP.catalogueName)
            .put("repo", entry.download.repo)
            .put("revision", entry.download.revision)
            .put("model_file", entry.llamaCpp.modelFile)
            .put("context", entry.llamaCpp.context)
            .put("ubatch", entry.llamaCpp.ubatch)
            .put("pager", JSONObject()
                .put("pool", entry.llamaCpp.pager.pool)
                .put("bias", entry.llamaCpp.pager.bias)
                .put("readers", entry.llamaCpp.pager.readers)
                .put("overlap", entry.llamaCpp.pager.overlap))
        val files = JSONArray()
        entry.download.files.forEach { file ->
            val item = JSONObject().put("path", file.path).put("bytes", file.bytes)
            file.sha256?.let { item.put("sha256", it) }
            files.put(item)
        }
        model.put("files", files)
        entry.download.repoDir?.let { model.put("repo_dir", it) }
        list.put(model)
        check(prefs.edit().putString(KEY_CUSTOM, list.toString()).commit()) { "Не удалось сохранить модель" }
    }
}
