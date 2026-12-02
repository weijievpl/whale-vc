package com.rvc.app

import java.io.File

/** Filesystem path validation for untrusted model manifests and ZIP entry names. */
internal object ArchivePathSafety {
    /** A model ID is a single directory component, never a relative/absolute path. */
    fun validateModelId(modelId: String): String {
        require(modelId.isNotBlank() && modelId.length <= 128) { "model_id 为空或过长" }
        require(modelId != "." && modelId != ".." && !modelId.startsWith('.')) {
            "model_id 不能是路径特殊项"
        }
        require(modelId.none {
            it == '/' || it == '\\' || it == ':' || it.code < 0x20 || it.code == 0x7f
        }) { "model_id 含有非法路径字符" }
        return modelId
    }

    /** Validate a portable relative file path from an untrusted manifest or ZIP. */
    fun validateRelativePath(relativePath: String): String {
        require(relativePath.isNotBlank() && !relativePath.startsWith('/') && !relativePath.startsWith('\\')) {
            "归档中包含绝对路径"
        }
        require('\\' !in relativePath && ':' !in relativePath &&
            relativePath.none { it.code < 0x20 || it.code == 0x7f }) {
            "归档路径含有非法字符"
        }
        val parts = relativePath.split('/')
        require(parts.all { it.isNotEmpty() && it != "." && it != ".." }) {
            "归档路径包含路径穿越或空路径段"
        }
        return relativePath
    }

    /** Resolve an untrusted ZIP/manifest path and ensure it remains beneath root. */
    fun resolveContained(root: File, relativePath: String): File {
        validateRelativePath(relativePath)
        val canonicalRoot = root.canonicalFile
        val target = File(canonicalRoot, relativePath).canonicalFile
        require(target.path.startsWith(canonicalRoot.path + File.separator)) {
            "归档路径超出目标目录"
        }
        return target
    }
}
