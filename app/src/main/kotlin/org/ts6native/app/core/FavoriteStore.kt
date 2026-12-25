package org.ts6native.app.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

data class FavoriteServer(
    val id: String = UUID.randomUUID().toString(),
    val label: String,
    val host: String,
    val port: Int = 9987,
    val nickname: String = "Android_User",
    val password: String = "",
)

/** 收藏服务器持久化存储（基于 SharedPreferences + org.json，零额外依赖）。 */
object FavoriteStore {
    private const val PREF_NAME = "ts6_favorites"
    private const val KEY_LIST = "servers_json"

    fun load(context: Context): List<FavoriteServer> {
        val raw = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_LIST, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        FavoriteServer(
                            id = o.optString("id", UUID.randomUUID().toString()),
                            label = o.optString("label", o.optString("host")),
                            host = o.optString("host"),
                            port = o.optInt("port", 9987),
                            nickname = o.optString("nickname", "Android_User"),
                            password = o.optString("password", ""),
                        ),
                    )
                }
            }.filter { it.host.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    fun save(context: Context, list: List<FavoriteServer>) {
        val arr = JSONArray()
        list.forEach { s ->
            arr.put(
                JSONObject().apply {
                    put("id", s.id)
                    put("label", s.label)
                    put("host", s.host)
                    put("port", s.port)
                    put("nickname", s.nickname)
                    put("password", s.password)
                },
            )
        }
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LIST, arr.toString())
            .apply()
    }

    fun addOrUpdate(context: Context, server: FavoriteServer): List<FavoriteServer> {
        val current = load(context).toMutableList()
        val idx = current.indexOfFirst { it.host.equals(server.host, ignoreCase = true) && it.port == server.port }
        if (idx >= 0) {
            current[idx] = server.copy(id = current[idx].id)
        } else {
            current.add(0, server)
        }
        save(context, current)
        return current
    }

    fun remove(context: Context, id: String): List<FavoriteServer> {
        val updated = load(context).filterNot { it.id == id }
        save(context, updated)
        return updated
    }
}
