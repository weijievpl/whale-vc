package com.rvc.app

import java.net.URI

/** Pure validation and URL construction for a GitHub-hosted voice catalog. */
object GitHubModelSource {
    const val DEFAULT_OWNER = "weijievpl"
    const val DEFAULT_REPO = "whale-vc-models"
    const val DEFAULT_CATALOG_PATH = "catalog.json"

    data class Config(val owner: String, val repo: String, val catalogUrl: String) {
        val displayName: String get() = "$owner/$repo"
    }

    fun fromRepository(repository: String, branch: String = "main", path: String = DEFAULT_CATALOG_PATH): Config? {
        val parts = repository.trim().split('/')
        if (parts.size != 2) return null
        val (owner, repo) = parts
        if (!isSafeSegment(owner) || !isSafeSegment(repo) || !isSafeBranch(branch)) return null
        val safePath = normalizeCatalogPath(path) ?: return null
        val url = "https://raw.githubusercontent.com/$owner/$repo/$branch/$safePath"
        return Config(owner, repo, url)
    }

    fun fromRawCatalogUrl(raw: String): Config? = runCatching {
        val uri = URI(raw.trim())
        require(uri.scheme.equals("https", true) && uri.host.equals("raw.githubusercontent.com", true))
        require(uri.userInfo == null && uri.port == -1 && uri.query == null && uri.fragment == null)
        val parts = uri.rawPath.removePrefix("/").split('/')
        require(parts.size >= 4)
        val owner = decodeSegment(parts[0])
        val repo = decodeSegment(parts[1])
        val branch = decodeSegment(parts[2])
        val path = parts.drop(3).joinToString("/") { decodeSegment(it) }
        require(isSafeSegment(owner) && isSafeSegment(repo) && isSafeBranch(branch))
        val safePath = normalizeCatalogPath(path) ?: error("catalog path")
        Config(owner, repo, "https://raw.githubusercontent.com/$owner/$repo/$branch/$safePath")
    }.getOrNull()

    fun validate(config: Config): Config? = fromRawCatalogUrl(config.catalogUrl)
        ?.takeIf { it.owner == config.owner && it.repo == config.repo }

    private fun normalizeCatalogPath(path: String): String? {
        val parts = path.trim().replace('\\', '/').split('/')
        if (parts.isEmpty() || parts.any { it.isBlank() || it == "." || it == ".." || !isSafeSegment(it) }) return null
        if (!parts.last().endsWith(".json", ignoreCase = true)) return null
        return parts.joinToString("/")
    }

    private fun isSafeBranch(branch: String): Boolean = branch.isNotBlank() && branch.length <= 100 &&
        branch.matches(Regex("[A-Za-z0-9._/-]+")) && !branch.startsWith('/') && !branch.endsWith('/') &&
        branch.split('/').none { it.isBlank() || it == "." || it == ".." }

    private fun isSafeSegment(value: String): Boolean = value.length in 1..100 &&
        value.matches(Regex("[A-Za-z0-9_.-]+")) && value != "." && value != ".."

    private fun decodeSegment(value: String): String {
        require(!value.contains('%')) { "encoded path segments are not accepted" }
        return value
    }
}
