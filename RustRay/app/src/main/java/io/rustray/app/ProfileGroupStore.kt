package io.rustray.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class ProfileGroup(
    val id: String,
    val name: String,
    val subscriptionUrl: String = "",
)

class ProfileGroupStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("rustray.profile_groups", Context.MODE_PRIVATE)

    fun load(): List<ProfileGroup> {
        val saved = runCatching {
            val array = JSONArray(prefs.getString(KEY_GROUPS, null) ?: "[]")
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val id = item.optString("id")
                    val name = item.optString("name").trim()
                    if (id.isNotBlank() && name.isNotBlank()) {
                        add(ProfileGroup(id, name, item.optString("subscriptionUrl")))
                    }
                }
            }
        }.getOrDefault(emptyList())
        val default = saved.firstOrNull { it.id == DEFAULT_ID } ?: DEFAULT_GROUP
        return listOf(default) + saved.filterNot { it.id == DEFAULT_ID }.distinctBy { it.id }
    }

    fun add(name: String, subscriptionUrl: String = ""): ProfileGroup? {
        val clean = name.trim()
        if (clean.isEmpty() || load().any { it.name.equals(clean, true) }) return null
        val group = ProfileGroup(UUID.randomUUID().toString(), clean, subscriptionUrl.trim())
        save(load() + group)
        return group
    }

    fun update(id: String, name: String, subscriptionUrl: String): Boolean {
        if (id.isBlank() || name.isBlank()) return false
        val groups = load()
        if (groups.none { it.id == id }) return false
        if (groups.any { it.id != id && it.name.equals(name.trim(), true) }) return false
        save(groups.map { group ->
            if (group.id == id) group.copy(
                name = name.trim(),
                subscriptionUrl = subscriptionUrl.trim(),
            ) else group
        })
        return true
    }

    fun remove(id: String): Boolean {
        if (id == DEFAULT_ID || load().none { it.id == id }) return false
        save(load().filterNot { it.id == id })
        if (selectedId() == id) select(DEFAULT_ID)
        return true
    }

    fun selectedId(): String = prefs.getString(KEY_SELECTED, DEFAULT_ID) ?: DEFAULT_ID

    fun select(id: String) {
        if (load().any { it.id == id }) prefs.edit().putString(KEY_SELECTED, id).apply()
    }

    private fun save(groups: List<ProfileGroup>) {
        val array = JSONArray()
        groups.distinctBy { it.id }.forEach {
            array.put(
                JSONObject()
                    .put("id", it.id)
                    .put("name", it.name)
                    .put("subscriptionUrl", it.subscriptionUrl),
            )
        }
        prefs.edit().putString(KEY_GROUPS, array.toString()).apply()
    }

    companion object {
        const val DEFAULT_ID = "default"
        val DEFAULT_GROUP = ProfileGroup(DEFAULT_ID, "Default")
        private const val KEY_GROUPS = "groups"
        private const val KEY_SELECTED = "selected_group"
    }
}
