package com.amurcanov.tgwsproxy

/** Applied before display, persistence and export. Reports still have a human-readable preview. */
object LogPrivacy {
    private val controls = Regex("""[\p{Cc}\p{Cf}&&[^\n\t]]""")
    private val urls = Regex("""(?i)\b(?:https?|wss?|tg|socks5?)://[^\s<>"']+""")
    private val headers = Regex("""(?i)\b(?:authorization|cookie|set-cookie)["']?[ \t]*[:=][^\r\n]*""")
    private val credentials = Regex(
        """(?i)\b(?:secret(?:[ _-]?key)?|(?:access[_-]?|refresh[_-]?|bot[_-]?)?token|password|api[_-]?key)["']?[ \t]*[:=][ \t]*(?:"[^"\\\r\n]*+(?:\\.[^"\\\r\n]*+)*+"?|'[^'\\\r\n]*+(?:\\.[^'\\\r\n]*+)*+'?|\S+)"""
    )
    private val keys = Regex("""(?i)\b(?:dd|ee)?[0-9a-f]{32,}\b""")
    private val ipv4 = Regex("""\b(?:[0-9]{1,3}\.){3}[0-9]{1,3}(?::[0-9]+)?\b""")
    private val ipv6 = Regex("""(?i)(?<![\w:])(?:[0-9a-f]{0,4}:){2,}[0-9a-f:.]+(?:%[\w.-]+)?""")
    private val email = Regex("""[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}""")
    private val domain = Regex("""(?i)(?<![\w])(?:[a-z0-9*_-]+\.)+[a-z*]{2,}(?![\w])""")
    private val path = Regex("""(?i)(?:[a-z]:\\|/(?:data|storage|sdcard|home|Users)/)[^\s"']+""")
    private val username = Regex("""(?<!\w)@[A-Za-z0-9_]{4,}""")

    fun sanitize(value: String): String {
        // Remove embedded controls before matching credentials and endpoints.
        val lines = if ('\r' in value) value.replace("\r\n", "\n").replace('\r', '\n') else value
        var safe = controls.replace(lines, "")
        if ("://" in safe) safe = urls.replace(safe, "[URL]")
        if (':' in safe || '=' in safe) {
            safe = headers.replace(safe, "[credential]")
            safe = credentials.replace(safe, "[credential]")
        }
        if (safe.length >= 32) safe = keys.replace(safe, "[key]")
        if ('.' in safe) safe = ipv4.replace(safe, "[IP]")
        if (':' in safe) safe = ipv6.replace(safe, "[IP]")
        if ('@' in safe) safe = email.replace(safe, "[email]")
        if ('.' in safe) safe = domain.replace(safe, "[domain]")
        if ('/' in safe || '\\' in safe) safe = path.replace(safe, "[path]")
        if ('@' in safe) safe = username.replace(safe, "[username]")
        return safe
    }
}
