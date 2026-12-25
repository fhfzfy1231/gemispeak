package org.ts6native.app.core

import android.content.Context
import com.github.manevolent.ts3j.identity.LocalIdentity
import com.github.manevolent.ts3j.util.Ts3Debugging
import java.io.File

/**
 * TeamSpeak 身份密钥（Ed25519）持久化存储。
 * 复用 `ts3-android-client` 方案：保存在私有目录 `filesDir/identity.ini`，确保重启后身份不变。
 */
object IdentityStore {
    private const val FILE_NAME = "identity.ini"
    private const val SECURITY_LEVEL = 8

    @Volatile
    private var cached: LocalIdentity? = null

    @Synchronized
    fun identity(context: Context): LocalIdentity {
        cached?.let { return it }

        val file = File(context.filesDir, FILE_NAME)
        val loaded = if (file.exists()) {
            runCatching { LocalIdentity.read(file) }.getOrNull()
        } else {
            null
        }

        val identity = loaded ?: LocalIdentity.generateNew(SECURITY_LEVEL).also {
            runCatching { it.save(file) }
        }

        cached = identity
        return identity
    }

    fun uid(context: Context): String =
        runCatching { identity(context).uid.toBase64() }.getOrDefault("?")

    fun enableDebug(enable: Boolean) {
        Ts3Debugging.setEnabled(enable)
    }
}
