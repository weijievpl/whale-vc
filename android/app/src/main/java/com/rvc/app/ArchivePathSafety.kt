package com.rvc.app

import java.io.File

/** Filesystem path validation for untrusted model manifests and ZIP entry names. */
internal object ArchivePathSafety {
    /** A model ID is a single directory component, never a relative/absolute path. */
    const val MAX_MODEL_ID_UTF8_BYTES = 178 // 200 - ".backup-" (8) - separator (1) - 13-digit timestamp

    fun validateModelId(modelId: String): String {
        require(modelId.isNotBlank() && modelId.toByteArray(Charsets.UTF_8).size <= MAX_MODEL_ID_UTF8_BYTES) {
            "model_id 为空或超过 UTF-8 字节长度限制"
        }
        require(modelId != "." && modelId != ".." && !modelId.startsWith('.')) {
            "model_id 不能是路径特殊项"
        }
        require(modelId.none {
            it == '/' || it == '\\' || it == ':' || it.code < 0x20 || it.code == 0x7f
        }) { "model_id 含有非法路径字符" }
        return modelId
    }

    /** Validate the name portion of the app's legacy disk:<directory> role ID. */
    fun validateDiskDirectoryName(name: String): String {
        require(name.isNotBlank() && name != "." && name != ".." &&
            name.toByteArray(Charsets.UTF_8).size <= MAX_MODEL_ID_UTF8_BYTES &&
            name.none { it == '/' || it == '\\' || it == ':' || it.code < 0x20 || it.code == 0x7f }) {
            "磁盘模型目录名无效"
        }
        return name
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

    fun isContainedDirectory(root: File, directory: File): Boolean = runCatching {
        val canonicalRoot = root.canonicalFile
        val canonicalDirectory = directory.canonicalFile
        canonicalDirectory.isDirectory && canonicalDirectory.path.startsWith(canonicalRoot.path + File.separator)
    }.getOrDefault(false)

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
