/*
 * Copyright (C) 2026 WhaleVC contributors
 * SPDX-License-Identifier: GPL-3.0-only
 */
package com.rvc.app

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 离线精标从哪里更新。现在没有下载源，[ORIGIN] 空着：只用应用里带的那份，一个请求都不发。
 *
 * 以后要开：[ORIGIN] 写自己的 https 网址，[KEYS] 写现在用的和下一把公钥（X.509，Base64）。私钥只放在签发的那台离线电脑上，不进仓库。
 * 还要先加「查看网络状态」权限，才分得出流量和 Wi-Fi；现在没有这个权限，分不出来。
 */
internal object SearchIndexConfig {
    const val ORIGIN = ""
    val KEYS: Map<String, String> = emptyMap()

    fun keys(): Map<String, PublicKey> = KEYS.mapValues { (_, key) -> KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(key))) }
}

/** 签过名的清单：新的一版是第几版、多大、摘要是什么。签名对不上的，里面写什么都不看。 */
internal class IndexManifest private constructor(
    val sequence: Int, private val reader: Int, private val issuedAt: Long, private val expiresAt: Long, val rows: Int, val full: Pack, val delta: Delta?,
) {
    /** 一个要下载的文件：压缩后和展开后各多大、摘要是什么。 */
    class Pack(val path: String, val bytes: Int, val sha: String, val textBytes: Int, val textSha: String)

    /** 只写了和 [from] 那一版差在哪。拼好以后，要和 [full] 展开的一模一样。 */
    class Delta(val pack: Pack, val from: Int, val baseSha: String)

    /** 现在能不能用；能用为 null。手机时间不准的，差一天以内不计较。 */
    fun refusal(nowMs: Long): String? = when {
        reader > READER -> "要新一点的鲸变才读得了"
        issuedAt > nowMs / 1000 + DAY_S -> "签发时间还没到"
        nowMs / 1000 >= expiresAt -> "清单过期了"
        else -> null
    }

    companion object {
        const val MOST_BYTES = 16 * 1024
        private const val READER = 1
        private const val DAY_S = 86_400L
        private val HASH = Regex("[0-9a-f]{64}")
        private val PATH = Regex("(?:full|delta)/[0-9a-z][0-9a-z-]{0,63}\\.bin")

        /** 先验签再读。[keys] 是应用里带的公钥，清单只能说用哪一把，不能自己带一把来。 */
        fun open(envelope: ByteArray, keys: Map<String, PublicKey>): IndexManifest {
            if (envelope.size > MOST_BYTES) throw BadIndex("清单太大")
            val sealed = parse(envelope)
            if (sealed.keys().asSequence().toSet() != setOf("keyId", "payloadBase64", "signatureBase64")) throw BadIndex("清单的格式不对")
            val key = keys[sealed.optString("keyId")] ?: throw BadIndex("不认得签名用的钥匙")
            val payload = decode(sealed.optString("payloadBase64"))
            val signed = runCatching {
                Signature.getInstance("SHA256withECDSA").run {
                    initVerify(key)
                    update(payload)
                    verify(decode(sealed.optString("signatureBase64")))
                }
            }.getOrDefault(false)
            if (!signed) throw BadIndex("签名对不上")
            val said = parse(payload)
            if (said.optString("project") != "whale-vc" || said.optString("channel") != "stable" || said.optInt("schema") != IndexText.SCHEMA) throw BadIndex("不是给这个应用的")
            return runCatching {
                IndexManifest(
                    said.getInt("sequence"), said.getInt("minReader"), said.getLong("issuedAt"), said.getLong("expiresAt"), said.getInt("rowCount"),
                    pack(said.getJSONObject("full")), said.optJSONObject("delta")?.let { Delta(pack(it), it.getInt("fromSequence"), it.getString("baseContentSha256")) },
                )
            }.getOrElse { throw if (it is BadIndex) it else BadIndex("清单缺了东西") }
        }

        private fun pack(said: JSONObject): Pack {
            val pack = Pack(said.getString("path"), said.getInt("bytes"), said.getString("sha256"), said.getInt("contentBytes"), said.getString("contentSha256"))
            val fine = PATH.matches(pack.path) && pack.bytes in 1..IndexText.MOST_PACKED && pack.textBytes in 1..IndexText.MOST_BYTES && HASH.matches(pack.sha) && HASH.matches(pack.textSha)
            return if (fine) pack else throw BadIndex("清单里的文件写得不对")
        }

        private fun parse(bytes: ByteArray): JSONObject = runCatching { JSONObject(bytes.toString(Charsets.UTF_8)) }.getOrElse { throw BadIndex("清单不是 JSON") }
        private fun decode(text: String): ByteArray = runCatching { Base64.getDecoder().decode(text) }.getOrElse { throw BadIndex("清单里的编码不对") }
    }
}

/**
 * 只写差别的那种更新（纯 JVM）：第一行是记号，第二行是新的抬头，然后一行一个改动，`-` 是去掉那一行，`+` 是添上那一行。
 * 去掉的得原来就有，添上的得原来没有；拼完按规矩重新排好，摘要对不上就整份不要。
 */
internal object IndexDelta {
    const val MAGIC = "whale-search-delta\t1"

    fun apply(base: ByteArray, delta: ByteArray): ByteArray {
        val said = IndexText.lines(delta)
        if (said.size < 2 || said[0] != MAGIC) throw BadIndex("增量的格式不对")
        val lines = IndexText.lines(base).drop(1).toHashSet()
        val touched = HashSet<String>()
        for (change in said.drop(2)) {
            val line = change.drop(1)
            val done = touched.add(line) && when (change.firstOrNull()) {
                '-' -> lines.remove(line)
                '+' -> lines.add(line)
                else -> false
            }
            if (!done) throw BadIndex("增量和手机里的这份对不上")
        }
        val sorted = lines.map { IndexText.Place(it) to it }.sortedBy { it.first }
        return buildString {
            append(said[1]).append('\n')
            for ((_, line) in sorted) append(line).append('\n')
        }.toByteArray(Charsets.UTF_8)
    }
}

/**
 * 手机里存着的几份（阻塞读写，在后台线程上调用）。应用里带的那份永远在；下载来的一版一个文件夹，最后才改「现在用哪一版」。
 * 写到一半被杀掉、存满了，现在用的那版一点不动；读的时候签名和摘要重新核一遍，坏了退回上一版，再坏就用应用里带的。
 */
internal class IndexStore(private val folder: () -> File, private val baseline: () -> ByteArray, private val keys: Map<String, PublicKey>) {
    /** 正在用的一份。[etag] 是下载源给这一版的记号；应用里带的没有。 */
    class Held(val index: SearchIndex, val sha: String, val etag: String?, val downloaded: Boolean)

    private class State(val active: Int, val before: Int, val accepted: Int, val etag: String?, val checked: Long)

    private val stateFile get() = File(folder(), "state.json")

    private fun state(): State = (ShelfFile.read(stateFile) ?: JSONObject()).let { State(it.optInt("active"), it.optInt("before"), it.optInt("accepted"), it.optString("etag").ifEmpty { null }, it.optLong("checked")) }

    private fun save(state: State): Boolean = ShelfFile.write(
        stateFile,
        JSONObject().put("active", state.active).put("before", state.before).put("accepted", state.accepted).put("etag", state.etag.orEmpty()).put("checked", state.checked).toString().toByteArray(Charsets.UTF_8),
    )

    /** 应用里带的那份都读不出来时抛 [BadIndex]。 */
    fun load(): Held {
        val packed = SearchIndex.read(baselineText())
        val state = state()
        for (sequence in listOf(state.active, state.before)) {
            // 装了新版应用，带的数据可能比下载过的还新。
            if (sequence <= packed.sequence) continue
            val (manifest, text) = runCatching { saved(sequence) }.getOrNull() ?: continue
            val index = runCatching { SearchIndex.read(text) }.getOrNull() ?: continue
            return Held(index, manifest.full.textSha, state.etag.takeIf { sequence == state.active }, downloaded = true)
        }
        return Held(packed, IndexText.sha256(baselineText()), null, downloaded = false)
    }

    private fun baselineText(): ByteArray = IndexText.unpack(baseline())

    private fun saved(sequence: Int): Pair<IndexManifest, ByteArray> {
        val home = File(folder(), "v$sequence")
        val sealed = File(home, MANIFEST)
        val body = File(home, BODY)
        if (sealed.length() > IndexManifest.MOST_BYTES || body.length() > IndexText.MOST_BYTES) throw BadIndex("存着的文件太大")
        val manifest = IndexManifest.open(sealed.readBytes(), keys)
        val text = body.readBytes()
        if (manifest.sequence != sequence || IndexText.sha256(text) != manifest.full.textSha) throw BadIndex("存着的文件变了")
        return manifest to text
    }

    /** [held] 的原文，拼增量时用。 */
    fun text(held: Held): ByteArray = if (held.downloaded) saved(held.index.sequence).second else baselineText()

    /** 收下过的最高是第几版。比它旧的不再收，免得被人拿老数据换回去。 */
    fun accepted(): Int = state().accepted

    fun checkedAt(): Long = state().checked

    fun checked(at: Long) {
        val was = state()
        save(State(was.active, was.before, was.accepted, was.etag, at))
    }

    /** 换上新的一版。没存成返回 false，原来那份照用。 */
    fun commit(now: Held, manifest: IndexManifest, envelope: ByteArray, text: ByteArray, etag: String?): Boolean {
        val home = File(folder(), "v${manifest.sequence}")
        val part = File(folder(), "v${manifest.sequence}.part")
        val stored = try {
            part.deleteRecursively()
            if (!part.mkdirs()) throw IOException("建不了文件夹")
            for ((name, bytes) in listOf(BODY to text, MANIFEST to envelope)) FileOutputStream(File(part, name)).use {
                it.write(bytes)
                it.fd.sync()
            }
            home.deleteRecursively()
            part.renameTo(home)
        } catch (_: IOException) {
            false
        }
        if (!stored) {
            part.deleteRecursively()
            return false
        }
        val was = state()
        val before = if (now.downloaded) now.index.sequence else 0
        if (!save(State(manifest.sequence, before, maxOf(was.accepted, manifest.sequence), etag, was.checked))) return false
        folder().listFiles { file -> file.isDirectory && file.name != "v${manifest.sequence}" && file.name != "v$before" }.orEmpty().forEach { it.deleteRecursively() }
        return true
    }

    private companion object {
        const val BODY = "index.tsv"
        const val MANIFEST = "manifest.json"
    }
}

/**
 * 去自己的下载源看看有没有新的离线精标（纯 JVM）。
 *
 * 没配下载源就什么都不做。配了的，一天最多看一次，正在变声、正在打字时不看。没变就只问一句；变了的，差得不多只下差别，不然下整份。
 * 签名、摘要、大小、版本先后，哪样不对都不换，手机里那份照用。
 */
internal class IndexSync(
    private val origin: String,
    private val keys: Map<String, PublicKey>,
    private val store: IndexStore,
    private val fetch: suspend (url: String, etag: String?, most: Int) -> Reply,
    private val now: () -> Long = System::currentTimeMillis,
) {
    class Reply(val code: Int, val bytes: ByteArray = ByteArray(0), val etag: String? = null)

    /** 这一趟怎么样。[held] 不为空时是换上的新版，[why] 是没换的原因，只进诊断报告。 */
    class Result(val held: IndexStore.Held? = null, val why: String? = null)

    val on: Boolean get() = origin.isNotEmpty() && keys.isNotEmpty()

    /** [quiet] 是现在适不适合。 */
    suspend fun check(held: IndexStore.Held, quiet: () -> Boolean = { true }): Result {
        if (!on || !quiet() || now() - store.checkedAt() in 0 until DAY_MS) return Result()
        // 先记下看过了：没连上的，也等到明天再试。
        store.checked(now())
        return try {
            look(held)
        } catch (bad: BadIndex) {
            Result(why = bad.message)
        } catch (failed: IOException) {
            Result(why = "没连上：${PlainWords.why(failed)}")
        }
    }

    private suspend fun look(held: IndexStore.Held): Result {
        val reply = fetch("$origin$PATH/manifest.json", held.etag, IndexManifest.MOST_BYTES)
        if (reply.code == HttpURLConnection.HTTP_NOT_MODIFIED && held.etag != null) return Result()
        if (reply.code != HttpURLConnection.HTTP_OK) throw BadIndex("清单返回 ${reply.code}")
        val manifest = IndexManifest.open(reply.bytes, keys)
        manifest.refusal(now())?.let { throw BadIndex(it) }
        val mine = held.index.sequence
        if (manifest.sequence == mine) return if (manifest.full.textSha == held.sha) Result() else throw BadIndex("版本号一样，内容却不一样")
        if (manifest.sequence < maxOf(mine, store.accepted())) throw BadIndex("比收下过的还旧")
        val text = patched(held, manifest) ?: whole(manifest)
        val index = SearchIndex.read(text)
        if (index.sequence != manifest.sequence || index.size + index.dropped != manifest.rows || index.size == 0) throw BadIndex("内容和清单对不上")
        if (!store.commit(held, manifest, reply.bytes, text, reply.etag)) throw BadIndex("没能存下来")
        return Result(IndexStore.Held(index, manifest.full.textSha, reply.etag, downloaded = true))
    }

    private suspend fun whole(manifest: IndexManifest): ByteArray = body(manifest.full)

    /** 用差别拼出来的；用不了、拼不对为 null，改下整份。 */
    private suspend fun patched(held: IndexStore.Held, manifest: IndexManifest): ByteArray? {
        val delta = manifest.delta ?: return null
        if (delta.from != held.index.sequence || delta.baseSha != held.sha || delta.pack.bytes * 10L >= manifest.full.bytes * 6L) return null
        return try {
            IndexDelta.apply(store.text(held), body(delta.pack)).takeIf { it.size == manifest.full.textBytes && IndexText.sha256(it) == manifest.full.textSha }
        } catch (_: BadIndex) {
            null
        } catch (_: IOException) {
            null
        }
    }

    private suspend fun body(pack: IndexManifest.Pack): ByteArray {
        val reply = fetch("$origin$PATH/${pack.path}", null, pack.bytes)
        if (reply.code != HttpURLConnection.HTTP_OK || reply.bytes.size != pack.bytes || IndexText.sha256(reply.bytes) != pack.sha) throw BadIndex("下来的文件不对")
        val text = IndexText.unpack(reply.bytes, most = pack.textBytes)
        if (text.size != pack.textBytes || IndexText.sha256(text) != pack.textSha) throw BadIndex("展开的内容不对")
        return text
    }

    companion object {
        const val PATH = "/search/v1"
        const val DAY_MS = 86_400_000L

        /** 真去下载。不跟着跳转，不带别的东西，多一个字节就停。 */
        suspend fun download(url: String, etag: String?, most: Int): Reply = withContext(Dispatchers.IO) {
            val connection = (URL(url).openConnection() as? HttpURLConnection) ?: throw IOException("地址不对")
            try {
                connection.connectTimeout = TIMEOUT_MS
                connection.readTimeout = TIMEOUT_MS
                connection.instanceFollowRedirects = false
                connection.useCaches = false
                connection.setRequestProperty("Accept-Encoding", "identity")
                if (etag != null) connection.setRequestProperty("If-None-Match", etag)
                val code = connection.responseCode
                if (code != HttpURLConnection.HTTP_OK) return@withContext Reply(code)
                val bytes = connection.inputStream.use { stream ->
                    val room = ByteArray(most + 1)
                    var size = 0
                    while (size < room.size) {
                        val got = stream.read(room, size, room.size - size)
                        if (got < 0) break
                        size += got
                    }
                    if (size > most) throw IOException("比说好的大")
                    room.copyOf(size)
                }
                Reply(code, bytes, connection.getHeaderField("ETag"))
            } finally {
                connection.disconnect()
            }
        }

        private const val TIMEOUT_MS = 10_000
    }
}
