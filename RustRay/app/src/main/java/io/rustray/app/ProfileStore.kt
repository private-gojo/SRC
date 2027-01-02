package io.rustray.app

import android.content.Context
import java.io.File

class ProfileStore(context: Context) {
    private val appCtx = context.applicationContext
    private val profilesFile = File(appCtx.filesDir, "profiles.json")
    private val selectedFile = File(appCtx.filesDir, "selected_profile.txt")

    init {
        migrateLegacyPrefsIfNeeded()
    }

    private fun migrateLegacyPrefsIfNeeded() = locked {
        if (!profilesFile.exists()) {
            runCatching {
                val prefs = appCtx.getSharedPreferences("rustray.profiles", Context.MODE_PRIVATE)
                val legacyList = prefs.getString(KEY_LIST, null)
                val legacySelected = prefs.getString(KEY_SELECTED, null)
                if (!legacyList.isNullOrEmpty()) {
                    writeAtomic(profilesFile, legacyList)
                }
                if (!legacySelected.isNullOrEmpty() && !selectedFile.exists()) {
                    writeAtomic(selectedFile, legacySelected)
                }
            }
        }
    }

    @Synchronized
    fun load(): MutableList<Profile> = locked {
        val raw = runCatching {
            if (profilesFile.exists()) profilesFile.readText() else null
        }.getOrNull()
        Profile.decodeList(raw).toMutableList()
    }

    @Synchronized
    fun save(profiles: List<Profile>) = locked {
        writeAtomic(profilesFile, Profile.encodeList(profiles))
    }

    @Synchronized
    fun selectedId(): String? = locked { runCatching {
        if (selectedFile.exists()) selectedFile.readText().trim().takeIf { it.isNotEmpty() } else null
    }.getOrNull() }

    @Synchronized
    fun select(id: String?) = locked {
        if (id.isNullOrBlank()) {
            runCatching { selectedFile.delete() }
        } else {
            writeAtomic(selectedFile, id)
        }
    }

    @Synchronized
    fun find(id: String?): Profile? = locked {
        id?.let { wanted -> load().firstOrNull { it.id == wanted } }
    }

    @Synchronized
    fun selected(): Profile? = locked {
        val profiles = load()
        val id = selectedId()
        profiles.firstOrNull { it.id == id } ?: profiles.firstOrNull()
    }

    @Synchronized
    fun upsert(profile: Profile) = locked {
        val profiles = load()
        val index = profiles.indexOfFirst { it.id == profile.id }
        if (index >= 0) profiles[index] = profile else profiles.add(profile)
        save(profiles)
    }

    @Synchronized
    fun updatePingResults(
        results: Map<String, Pair<String, Long?>>,
        clearProfileIds: Set<String> = emptySet(),
    ) = locked {
        if (results.isNotEmpty() || clearProfileIds.isNotEmpty()) {
            val profiles = load()
            var changed = false
            val updated = profiles.map { profile ->
                if (profile.id in clearProfileIds) {
                    changed = true
                    profile.copy(
                        pingTested = false,
                        pingStatus = "",
                        pingLatencyMs = null,
                    )
                } else {
                    val result = results[profile.id] ?: return@map profile
                    changed = true
                    profile.copy(
                        pingTested = true,
                        pingStatus = result.first,
                        pingLatencyMs = result.second,
                    )
                }
            }
            if (changed) save(updated)
        }
    }
    @Synchronized
    fun replaceSubscriptionProfiles(
        groupId: String,
        incomingProfiles: List<Profile>,
        protectedProfileId: String?,
    ): Int = locked {
        require(groupId.isNotBlank()) { "Invalid group" }
        require(incomingProfiles.isNotEmpty()) { "Subscription contains no valid profiles" }

        val current = load()
        val managed = current.filter { it.groupId == groupId && it.subscriptionManaged }
        val protected = managed.firstOrNull { it.id == protectedProfileId }
        val usedOldIds = mutableSetOf<String>()
        val usedKeys = mutableSetOf<String>()
        val refreshed = mutableListOf<Profile>()

        for (incoming in incomingProfiles) {
            val key = subscriptionIdentity(incoming)
            if (!usedKeys.add(key)) continue
            val match = managed.firstOrNull {
                it.id !in usedOldIds && subscriptionIdentity(it) == key
            }
            if (match != null) {
                usedOldIds.add(match.id)
                if (match.id == protectedProfileId) continue
                refreshed += incoming.copy(
                    id = match.id,
                    groupId = groupId,
                    subscriptionManaged = true,
                )
            } else {
                refreshed += incoming.copy(
                    groupId = groupId,
                    subscriptionManaged = true,
                )
            }
        }

        val replacement = buildList {
            addAll(current.filterNot { it.groupId == groupId && it.subscriptionManaged })
            addAll(refreshed)
            if (protected != null && none { it.id == protected.id }) add(protected)
        }
        save(replacement)

        val selected = selectedId()
        if (selected != null && replacement.none { it.id == selected }) {
            select(replacement.firstOrNull()?.id)
        }
        refreshed.size + if (protected != null && refreshed.none { it.id == protected.id }) 1 else 0
    }

    private fun subscriptionIdentity(profile: Profile): String = listOf(
        profile.protocol.wire,
        profile.server.lowercase(),
        profile.port.toString(),
        profile.credential,
        profile.shadowsocksMethod,
        profile.sshUsername,
        profile.sshTransport.wire,
        profile.network.wire,
        profile.security.wire,
        profile.sni.lowercase(),
        profile.host.lowercase(),
        profile.path,
        profile.serviceName,
        profile.flow,
    ).joinToString("|")

    @Synchronized
    fun delete(id: String) = locked {
        val profiles = load()
        profiles.removeAll { it.id == id }
        save(profiles)
        if (selectedId() == id) select(profiles.firstOrNull()?.id)
    }

    private fun writeAtomic(target: File, content: String) {
        runCatching {
            val tmp = File(target.parentFile, "${target.name}.tmp")
            tmp.writeText(content)
            if (!tmp.renameTo(target)) {
                target.writeText(content)
                tmp.delete()
            }
        }
    }

    private inline fun <T> locked(block: () -> T): T = synchronized(STORE_LOCK, block)

    companion object {
        private val STORE_LOCK = Any()
        private const val KEY_LIST = "profiles"
        private const val KEY_SELECTED = "selected"
    }
}
