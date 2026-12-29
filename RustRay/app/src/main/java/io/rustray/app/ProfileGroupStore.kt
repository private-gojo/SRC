package io.rustray.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class ProfileGroup(val id: String, val name: String)

class ProfileGroupStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("rustray.profile_groups", Context.MODE_PRIVATE)

    fun load(): List<ProfileGroup> {
        val groups = runCatching {
            val array = JSONArray(prefs.getString(KEY_GROUPS, null) ?: "[]")
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val id = item.optString("id")
                    val name = item.optString("name").trim()
                    if (id.isNotBlank() && name.isNotBlank()) add(ProfileGroup(id, name))
                }
            }
        }.getOrDefault(emptyList())
        return (listOf(DEFAULT_GROUP) + groups.filterNot { it.id == DEFAULT_ID })
            .distinctBy { it.id }
    }

    fun add(name: String): ProfileGroup? {
        val clean = name.trim()
        if (clean.isEmpty() || load().any { it.name.equals(clean, true) }) return null
        val group = ProfileGroup(UUID.randomUUID().toString(), clean)
        save(load().filterNot { it.id == DEFAULT_ID } + group)
        return group
    }

    fun selectedId(): String = prefs.getString(KEY_SELECTED, DEFAULT_ID) ?: DEFAULT_ID

    fun select(id: String) {
        if (load().any { it.id == id }) prefs.edit().putString(KEY_SELECTED, id).apply()
    }

    private fun save(groups: List<ProfileGroup>) {
        val array = JSONArray()
        groups.forEach { array.put(JSONObject().put("id", it.id).put("name", it.name)) }
        prefs.edit().putString(KEY_GROUPS, array.toString()).apply()
    }

    companion object {
        const val DEFAULT_ID = "default"
        val DEFAULT_GROUP = ProfileGroup(DEFAULT_ID, "Default")
        private const val KEY_GROUPS = "groups"
        private const val KEY_SELECTED = "selected_group"
    }
}
