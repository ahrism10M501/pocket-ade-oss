package dev.pocketade

import java.net.URI

sealed interface AppLink {
    data class PcFile(val path: String) : AppLink
    data class External(val uri: String) : AppLink
    /** A web address on the PC itself (`http://localhost:3000/x`): opened through an SSH tunnel. [rest] is path, query and fragment. */
    data class PcWeb(val https: Boolean, val port: Int, val rest: String) : AppLink
    data class Unsupported(val message: String) : AppLink
}

/** CommonMark's angle destinations allow spaces; an optional title is not part of a URL. */
fun markdownDestination(source: String): String {
    val value = source.trim()
    if (value.startsWith('<')) return value.substring(1).substringBefore('>')
    val destination = StringBuilder()
    var index = 0
    while (index < value.length) {
        val c = value[index]
        if (c == '\\' && index + 1 < value.length && value[index + 1] in " ()<>\\\"'") {
            destination.append(value[index + 1]); index += 2
        } else if (c.isWhitespace()) break
        else { destination.append(c); index++ }
    }
    return destination.toString()
}

/** Decode Markdown destinations once. The PC, not this parser, authorizes file paths. */
fun appLink(destination: String): AppLink {
    val raw = destination.trim()
    if (raw.isEmpty() || raw.any { it.code < 32 || it.code == 127 })
        return AppLink.Unsupported("올바른 링크가 아닙니다.")
    if (raw.startsWith("//")) return AppLink.External("https:$raw")
    val scheme = Regex("^([A-Za-z][A-Za-z0-9+.-]*):").find(raw)?.groupValues?.get(1)?.lowercase()
    if (scheme == "http" || scheme == "https") pcWeb(raw, scheme == "https")?.let { return it }
    if (scheme in setOf("http", "https", "mailto", "tel")) return AppLink.External(raw)
    if (scheme != null && scheme != "file") return AppLink.Unsupported("지원하지 않는 링크 형식입니다.")
    val uri = runCatching { URI(raw.replace(" ", "%20")) }.getOrNull()
        ?: return AppLink.Unsupported("파일 링크의 경로를 읽을 수 없습니다.")
    if (scheme == "file" && (uri.userInfo != null || uri.port != -1 ||
            !uri.host.isNullOrBlank() && !uri.host.equals("localhost", true) || uri.rawAuthority != null && uri.host == null))
        return AppLink.Unsupported("이 PC의 파일 링크만 열 수 있습니다.")
    if (uri.rawQuery != null) return AppLink.Unsupported("파일 링크에 쿼리를 사용할 수 없습니다.")
    var path = uri.path.orEmpty()
    if (path.isBlank() || path.any { it.code < 32 || it.code == 127 } || scheme == "file" && !path.startsWith('/'))
        return AppLink.Unsupported("파일 경로가 필요합니다.")
    val suffix = Regex(":([1-9][0-9]*)(?::[1-9][0-9]*)?$").find(path)
        ?.takeIf { uri.rawPath.endsWith(it.value) }
    if (suffix != null) path = path.substring(0, suffix.range.first)
    return AppLink.PcFile(path)
}

private val PC_HOSTS = setOf("localhost", "127.0.0.1", "0.0.0.0", "[::1]", "[::]")
private val WEB = Regex("^https?://([^/?#@]+?)(?::([0-9]{1,5}))?([/?#].*)?$", RegexOption.IGNORE_CASE)

/** `localhost`, loopback and 0.0.0.0 (what dev servers print) mean the PC; a name with a user part or another host does not. */
private fun pcWeb(raw: String, https: Boolean): AppLink? {
    val m = WEB.matchEntire(raw) ?: return null
    if (m.groupValues[1].lowercase() !in PC_HOSTS) return null
    val port = m.groupValues[2].takeIf { it.isNotEmpty() }?.toIntOrNull() ?: if (https) 443 else 80
    if (port !in 1..65535) return AppLink.Unsupported("포트 번호가 올바르지 않습니다.")
    return AppLink.PcWeb(https, port, m.groupValues[3].ifEmpty { "/" })
}
