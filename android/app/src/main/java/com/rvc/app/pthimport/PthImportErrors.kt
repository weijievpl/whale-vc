package com.rvc.app.pthimport

import com.rvc.app.PlainWords

/**
 * 用户主动取消导入（PR-D2a）。继承 CancellationException：协程里自然传播，
 * 且 PthConvert 绝不把它当成“导入失败”交给 onFail。
 */
class PthImportCancelled : java.util.concurrent.CancellationException("导入已取消")

/**
 * 导入失败的用户可读文案（不含堆栈、不含文件绝对路径）。
 */
object PthImportErrors {
    const val ERR_NOT_PTH = "这个 .pth 是旧版格式，请先在电脑上用新版 PyTorch 重新保存"
    const val ERR_TOO_LARGE = "模型太大，这台手机的内存装不下"
    const val ERR_NO_DISK = "手机存储空间不够，请清理后再试"
    const val ERR_TEMPLATE_MISSING = "安装包不完整，请重新安装鲸变"
    const val ERR_VOICE_EXISTS = "你已经有同名的音色了，原来的没动；要换成这一个，先删掉原来的"

    /** T-196：同名的那个好好的，本来想给它补上快速声码器，没补成。 */
    fun patchFailed(why: String?): String = "你已经有这个音色了，原来的没动；快速声码器没补上：${PlainWords.reason(why)}"

    /** 不管是哪一步发现转不成，给用户的都是这一句；查到的原因另外记进诊断报告。 */
    const val ERR_CONVERT = "转换中途出错，请再试一次"
    const val ERR_BAD_RESULT = "转换出来的音色用不了，请换一个 .pth 试试"
    private const val ERR_BAD_INDEX = "这个索引用不了，请选训练时一起生成的 .index"

    /** Issue #195：形状不符 / 缺张量 / 维度不对——说清哪些能用、哪些不能用。 */
    const val ERR_STRUCTURE_MISMATCH =
        "这个 .pth 用不了，要 RVC v1 / v2 导出的成品。GPT-SoVITS、So-VITS-SVC 的模型和训练存档（G_xxx.pth、D_xxx.pth）都不行。" +
            "手上没有合适的，可以先装一个试机音色"

    /** Issue #195：没有 weight 键，多半是训练存档。 */
    const val ERR_TRAINING_CHECKPOINT = "这是训练存档（G_xxx.pth、D_xxx.pth），用不了。请选训练完导出的那个 .pth，一般几十 MB"

    const val ERR_GPT_SOVITS = "这是 GPT-SoVITS 的模型，用来把文字念出来的，鲸变用不了。请换一个 RVC v1 / v2 模型"
    const val ERR_ENCRYPTED = "这个模型加了密，只有它自己的软件能用。请换一个没加密的 .pth"

    /** T-130：Applio 等工具能选别的声码器，结构完全不同。说清是哪一项、在哪里改。 */
    fun otherVocoder(name: String): String {
        val what = if (name == PthTraits.UNKNOWN_VOCODER) "非标准声码器" else " $name 声码器"
        return "这个模型用的是$what，鲸变用不了。请在 Applio 里把声码器选成 HiFi-GAN 重新训练，或换一个 RVC v1 / v2 模型"
    }

    /** T-133：形状都对得上、倍率却不同的模型，硬转出来是杂音，所以在导入前拦下。 */
    fun otherUpsampling(actual: List<Int>, version: String, sr: Int, expected: List<Int>): String {
        PlainWords.keepOriginal("每级放大 ${actual.joinToString("×")}，标准的 $version ${sr / 1000}k 是 ${expected.joinToString("×")}")
        return "这个模型的训练配置不标准，转出来会是杂音，用不了。请换一个 RVC v1 / v2 模型"
    }

    /** T-130：特征不是同一套，转换能成功、声音却听不清，所以在导入前拦下。 */
    fun otherEmbedder(name: String): String =
        "这个模型是按 $name 特征训练的，鲸变只认 ContentVec，转出来会听不清，用不了。" +
            "请在 Applio 里把特征选成 contentvec 重新训练，或换一个 RVC v1 / v2 模型"

    fun userMessage(e: Exception): String {
        val m = e.message ?: return "导入失败：${PlainWords.UNKNOWN}"
        if (m == ERR_GPT_SOVITS || m == ERR_ENCRYPTED) return m
        val said = when {
            m.contains("不是新版 PyTorch") || m.contains("不支持的压缩方式") -> ERR_NOT_PTH
            m.contains("没有 weight") -> ERR_TRAINING_CHECKPOINT
            m.contains("形状不符") || m.contains("结构和模板不一致") || m.contains("不是 RVC 模型") -> ERR_STRUCTURE_MISMATCH
            m.contains("超过 64 MiB") || m.contains("超过 2 GiB") -> "文件太大，或者已经损坏"
            m.contains("pickle 指令") -> "这个 .pth 里有鲸变读不懂的内容，用不了，请换一个试试"
            m.contains("metric") || m.contains("fourcc") || m.contains("IwFl") || m.contains("ilar") -> ERR_BAD_INDEX
            else -> return "导入失败：${PlainWords.why(e)}"
        }
        PlainWords.keepOriginal(m)
        return said
    }
}
