package com.rvc.app.pthimport

/**
 * 用户主动取消导入（PR-D2a）。继承 CancellationException：协程里自然传播，
 * 且 PthConvert 绝不把它当成“导入失败”交给 onFail。
 */
class PthImportCancelled : java.util.concurrent.CancellationException("导入已取消")

/**
 * 导入失败的用户可读文案（不含堆栈、不含文件绝对路径）。
 */
object PthImportErrors {
    const val ERR_NOT_PTH = "不是新版 PyTorch 格式（旧版 .pth 需要先在电脑上用新版 torch 重新保存）"
    const val ERR_TOO_LARGE = "模型过大，当前设备内存不足，请在电脑上转换"
    const val ERR_NO_DISK = "存储空间不足"
    const val ERR_TEMPLATE_MISSING = "转换模板缺失，请确认安装包完整"
    const val ERR_INDEX_UNKNOWN_VOICE = "不知道该索引属于哪个音色，请和 .pth 一起导入，或把文件名改成含音色名"

    fun userMessage(e: Exception): String {
        val m = e.message ?: return "导入失败（未知错误）"
        return when {
            m.contains("不是新版 PyTorch") -> ERR_NOT_PTH
            m.contains("超过 64 MiB") || m.contains("超过 2 GiB") -> "文件疑似畸形或过大，已拒绝导入"
            m.contains("pickle 指令") -> "该 .pth 含有不支持的 pickle 指令，无法导入"
            m.contains("不支持的压缩方式") -> "该 .pth 使用了不支持的 zip 压缩方式"
            m.contains("metric") -> "该 .index 不是 L2 距离索引，无法导入"
            m.contains("fourcc") || m.contains("IwFl") || m.contains("ilar") -> "该 .index 文件格式不受支持"
            else -> "导入失败：${m.lineSequence().first()}"
        }
    }
}
