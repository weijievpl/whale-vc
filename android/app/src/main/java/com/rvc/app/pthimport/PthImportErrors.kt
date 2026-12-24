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
    const val ERR_VOICE_EXISTS = "该音色已存在，如需更新索引请先删除后重新导入"
    const val ERR_INDEX_UNKNOWN_VOICE = "不知道该索引属于哪个音色，请和 .pth 一起导入，或把文件名改成含音色名"

    /** Issue #195：所有「结构对不上」类失败的统一收尾指引。 */
    const val GUIDE_STANDARD_RVC =
        "请改用标准 RVC v1 / v2 推理权重（训练完成后导出的单个 .pth，一般几十 MB），或直接到模型页「内置模型」一键下载。"

    /** Issue #195：形状不符 / 缺张量 / 维度不对——用直白中文说明常见原因。 */
    const val ERR_STRUCTURE_MISMATCH =
        "这个 .pth 不是本应用支持的标准 RVC 推理模型，转换时结构对不上。常见原因：" +
            "① 下载的是 GPT-SoVITS、So-VITS-SVC 等其他项目的模型；" +
            "② 选的是训练过程存档（生成器检查点 G_xxx.pth 或判别器 D_xxx.pth），不是导出的推理权重；" +
            "③ 模型用了非标准的 HuBERT / ContentVec 特征维度训练。" + GUIDE_STANDARD_RVC

    /** Issue #195：没有 weight 键，多半是训练存档。 */
    const val ERR_TRAINING_CHECKPOINT =
        "这是训练过程存档（G_xxx.pth / D_xxx.pth），不是可直接使用的推理权重。" + GUIDE_STANDARD_RVC

    /** T-130：Applio 等工具能选别的声码器，结构完全不同。说清是哪一项、在哪里改。 */
    fun otherVocoder(name: String): String {
        val what = if (name == PthTraits.UNKNOWN_VOCODER) "非标准声码器" else " $name 声码器"
        return "这个模型用的是$what，本应用支持 HiFi-GAN 和 MRF HiFi-GAN，无法转换。请在训练工具（如 Applio）里把声码器选成 HiFi-GAN 重新训练，" +
            "或换一个标准 RVC v1 / v2 模型。"
    }

    /** T-133：形状都对得上、倍率却不同的模型，硬转出来是杂音，所以在导入前拦下。 */
    fun otherUpsampling(actual: List<Int>, version: String, sr: Int, expected: List<Int>): String =
        "这个模型每级放大的倍数是 ${actual.joinToString("×")}，标准的 $version ${sr / 1000}k 是 ${expected.joinToString("×")}，" +
            "转出来会是杂音，无法导入。请换一个用标准配置训练的 RVC v1 / v2 模型。"

    /** T-130：特征不是同一套，转换能成功、声音却听不清，所以在导入前拦下。 */
    fun otherEmbedder(name: String): String =
        "这个模型是按 $name 特征训练的，本应用用的是 ContentVec，转出来会听不清在说什么，无法导入。" +
            "请在训练工具（如 Applio）里把特征提取选成 contentvec 重新训练，或换一个标准 RVC v1 / v2 模型。"

    fun userMessage(e: Exception): String {
        val m = e.message ?: return "导入失败（未知错误）"
        return when {
            m.contains("不是新版 PyTorch") -> ERR_NOT_PTH
            m.contains("没有 weight") -> ERR_TRAINING_CHECKPOINT
            m.contains("形状不符") || m.contains("结构和模板不一致") || m.contains("不是 RVC 模型") -> ERR_STRUCTURE_MISMATCH
            m.contains("超过 64 MiB") || m.contains("超过 2 GiB") -> "文件疑似畸形或过大，已拒绝导入"
            m.contains("pickle 指令") -> "该 .pth 含有不支持的 pickle 指令，无法导入"
            m.contains("不支持的压缩方式") -> "该 .pth 使用了不支持的 zip 压缩方式"
            m.contains("metric") -> "该 .index 不是 L2 距离索引，无法导入"
            m.contains("fourcc") || m.contains("IwFl") || m.contains("ilar") -> "该 .index 文件格式不受支持"
            else -> "导入失败：${m.lineSequence().first()}"
        }
    }
}
