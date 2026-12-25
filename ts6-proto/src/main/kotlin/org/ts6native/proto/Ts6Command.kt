package org.ts6native.proto

/**
 * TeamSpeak 命令行编码/解码/转义工具（净室实现）。
 * TS6 服务端单条命令行长度上限约 9.2 KB，超长会被服务端静默丢弃。
 */
data class Ts6Command(
    val name: String,
    val params: Map<String, String> = emptyMap(),
) {
    /** 将命令序列化为 TeamSpeak 协议文本行（不含末尾换行）。 */
    fun encode(): String {
        val sb = StringBuilder(name)
        for ((k, v) in params) {
            sb.append(' ').append(k).append('=').append(escape(v))
        }
        return sb.toString()
    }

    /** 检查编码后的 UTF-8 字节长度是否超过服务端上限。 */
    fun utf8Size(): Int = encode().toByteArray(Charsets.UTF_8).size

    companion object {
        /** 实测 TeamSpeak 6 服务端单条命令安全上限（留出少量余量）。 */
        const val MAX_COMMAND_BYTES = 9000

        fun build(name: String, vararg pairs: Pair<String, Any?>): Ts6Command {
            val map = LinkedHashMap<String, String>(pairs.size)
            for ((k, v) in pairs) {
                if (v != null) {
                    map[k] = v.toString()
                }
            }
            return Ts6Command(name, map)
        }

        /** 解析单条 TeamSpeak 命令行/通知行（仅取首个 `|` 段，多行记录可扩展）。 */
        fun parse(rawLine: String): Ts6Command {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) return Ts6Command("")
            val tokens = trimmed.split(' ')
            val cmdName = tokens[0]
            val params = LinkedHashMap<String, String>()
            for (i in 1 until tokens.size) {
                val tok = tokens[i]
                if (tok.isEmpty()) continue
                val eq = tok.indexOf('=')
                if (eq > 0) {
                    val key = tok.substring(0, eq)
                    val value = unescape(tok.substring(eq + 1))
                    params[key] = value
                } else {
                    params[tok] = ""
                }
            }
            return Ts6Command(cmdName, params)
        }

        fun escape(value: String): String {
            val sb = StringBuilder(value.length)
            for (ch in value) {
                when (ch) {
                    '\\' -> sb.append("\\\\")
                    '/' -> sb.append("\\/")
                    ' ' -> sb.append("\\s")
                    '|' -> sb.append("\\p")
                    '\u0007' -> sb.append("\\a")
                    '\b' -> sb.append("\\b")
                    '\u000C' -> sb.append("\\f")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    '\u000B' -> sb.append("\\v")
                    else -> sb.append(ch)
                }
            }
            return sb.toString()
        }

        fun unescape(value: String): String {
            val sb = StringBuilder(value.length)
            var i = 0
            while (i < value.length) {
                val ch = value[i]
                if (ch == '\\' && i + 1 < value.length) {
                    val next = value[i + 1]
                    when (next) {
                        '\\' -> sb.append('\\')
                        '/' -> sb.append('/')
                        's' -> sb.append(' ')
                        'p' -> sb.append('|')
                        'a' -> sb.append('\u0007')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'v' -> sb.append('\u000B')
                        else -> sb.append(next)
                    }
                    i += 2
                } else {
                    sb.append(ch)
                    i++
                }
            }
            return sb.toString()
        }
    }
}
