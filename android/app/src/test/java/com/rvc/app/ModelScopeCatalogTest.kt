package com.rvc.app

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelScopeCatalogTest {
    @Test fun parsesCommonSearchEnvelopeAndModelMetadata() {
        val json = JSONObject().put("Data", JSONObject().put("Models", JSONArray().put(
            JSONObject()
                .put("Name", "voice-model")
                .put("Namespace", "alice")
                .put("Downloads", "1234")
                .put("Likes", 56)
                .put("Description", "A sample RVC voice")
                .put("Tags", JSONArray().put("RVC").put(JSONObject().put("Name", "female")))
                .put("License", "Apache-2.0"),
        )))
        val result = ModelScopeCatalog.parseSearchResponse(json.toString())
        assertTrue(result.issues.toString(), result.issues.isEmpty())
        val model = result.models.single()
        assertEquals("alice/voice-model", model.repoId)
        assertEquals("voice-model", model.name)
        assertEquals("alice", model.author)
        assertEquals(1234L, model.downloads)
        assertEquals(56L, model.likes)
        assertEquals("A sample RVC voice", model.description)
        assertEquals(listOf("RVC", "female"), model.tags)
        assertEquals("Apache-2.0", model.license)
    }

    @Test fun parsesCaseAndSeparatorIndependentAliases() {
        val result = ModelScopeCatalog.parseSearchResponse(
            """{"results":[{"repo_id":"team/voice","model_name":"Voice","download_count":9,"like_count":3,"repo_url":"https://www.modelscope.cn/models/team/voice"}]}""",
        )
        val model = result.models.single()
        assertEquals("team/voice", model.repoId)
        assertEquals(9L, model.downloads)
        assertEquals(3L, model.likes)
        assertEquals("https://www.modelscope.cn/models/team/voice", model.modelUrl)
    }

    @Test fun parsesStringOrNumericCountersAndGracefullyDropsInvalidCounters() {
        val result = ModelScopeCatalog.parseSearchResponse(
            """{"data":{"items":[{"namespace":"n","name":"m","downloads":"1.2k","likes":-1}]}}""",
        )
        val model = result.models.single()
        assertNull(model.downloads)
        assertNull(model.likes)
    }

    @Test fun malformedSearchJsonReturnsIssueAndNoModels() {
        val result = ModelScopeCatalog.parseSearchResponse("{not-json")
        assertTrue(result.models.isEmpty())
        assertEquals(1, result.issues.size)
    }

    @Test fun missingSearchListReturnsGracefulEmptyIssue() {
        val result = ModelScopeCatalog.parseSearchResponse("""{"code":0,"message":"ok"}""")
        assertTrue(result.models.isEmpty())
        assertTrue(result.issues.isNotEmpty())
    }

    @Test fun searchResultCountIsBounded() {
        val entries = JSONArray()
        repeat(ModelScopeCatalog.MAX_MODELS + 1) { entries.put(JSONObject().put("repoId", "u/m$it")) }
        val result = ModelScopeCatalog.parseSearchResponse(JSONObject().put("data", entries).toString())
        assertTrue(result.models.isEmpty())
        assertTrue(result.issues.single().contains("上限"))
    }

    @Test fun invalidRepoIdentifiersAreRejectedInsteadOfConstructingModelCards() {
        val result = ModelScopeCatalog.parseSearchResponse(
            """{"models":[{"repoId":"../escape","name":"escape"},{"repoId":"safe/model","name":"Safe"}]}""",
        )
        assertEquals(listOf("safe/model"), result.models.map { it.repoId })
        assertEquals(1, result.issues.size)
    }

    @Test fun searchRequestUsesCurrentPublicPutEndpointAndBoundsPaging() {
        val request = ModelScopeCatalog.searchRequest("女声 RVC", page = 2, pageSize = 50)
        assertEquals("https://modelscope.cn/api/v1/dolphin/models", request.url)
        val body = JSONObject(request.jsonBody)
        assertEquals("女声 RVC", body.getString("Name"))
        assertEquals(2, body.getInt("PageNumber"))
        assertEquals(50, body.getInt("PageSize"))
        assertEquals("没说按什么排，就按下载量", "DownloadsCount", body.getString("SortBy"))
        assertEquals("", body.getString("Target"))
        assertEquals(0, body.getJSONArray("SingleCriterion").length())
        assertNull(runCatching { ModelScopeCatalog.searchRequest("x", page = 0) }.getOrNull())
        assertNull(runCatching { ModelScopeCatalog.searchRequest("x", pageSize = 101) }.getOrNull())
    }

    @Test fun parsesObservedPublicModelScopeSearchEnvelope() {
        val result = ModelScopeCatalog.parseSearchResponse(
            """{"Code":200,"Success":true,"Data":{"Model":{"TotalCount":3245,"Models":[{"Path":"aihobbyist","Name":"RVC_Model_Collection","ChineseName":"RVC模型合集","Downloads":475,"Stars":59,"CreatedBy":"baicai1145","Description":"公开模型","License":""}]}}}""",
        )
        val model = result.models.single()
        assertTrue(result.issues.toString(), result.issues.isEmpty())
        assertEquals("aihobbyist/RVC_Model_Collection", model.repoId)
        assertEquals("RVC_Model_Collection", model.name)
        assertEquals("RVC模型合集", model.displayName)
        assertEquals("baicai1145", model.author)
        assertEquals(475L, model.downloads)
        assertEquals(59L, model.likes)
        assertNull(model.license)
    }

    @Test fun repoFilesUrlEncodesSafeSegmentsAndRevision() {
        val url = ModelScopeCatalog.repoFilesUrl("team", "voice model", "release/1")
        assertTrue(url.startsWith("https://modelscope.cn/api/v1/models/team/voice%20model/repo/files?"))
        assertTrue(url.endsWith("Revision=release%2F1&Recursive=true"))
    }

    @Test fun repoFilesUrlRejectsTraversalAndMultiSegmentRepoName() {
        assertNull(runCatching { ModelScopeCatalog.repoFilesUrl("../x", "m") }.getOrNull())
        assertNull(runCatching { ModelScopeCatalog.repoFilesUrl("team", "../m") }.getOrNull())
        assertNull(runCatching { ModelScopeCatalog.repoFilesUrl("team", "group/model") }.getOrNull())
    }

    @Test fun urlPolicyAllowsOnlyExactHttpsModelScopeHosts() {
        assertTrue(ModelScopeCatalog.isAllowedUrl("https://modelscope.cn/models/a/b"))
        assertTrue(ModelScopeCatalog.isAllowedUrl("https://www.modelscope.cn/api/v1/models"))
        assertTrue(ModelScopeCatalog.isAllowedUrl("https://cdn-lfs-cn-1.modelscope.cn/prod/lfs-objects/id?auth_key=signed"))
        assertFalse(ModelScopeCatalog.isAllowedUrl("http://modelscope.cn/models/a/b"))
        assertFalse(ModelScopeCatalog.isAllowedUrl("https://modelscope.cn.evil.example/models/a/b"))
        assertFalse(ModelScopeCatalog.isAllowedUrl("https://cdn-lfs-cn-1.modelscope.cn.evil.example/files/x"))
        assertFalse(ModelScopeCatalog.isAllowedUrl("https://huggingface.co/a/b"))
    }

    @Test fun urlPolicyRejectsUserInfoAndNonStandardPorts() {
        assertFalse(ModelScopeCatalog.isAllowedUrl("https://user@modelscope.cn/models/a/b"))
        assertFalse(ModelScopeCatalog.isAllowedUrl("https://modelscope.cn:8443/models/a/b"))
        assertTrue(ModelScopeCatalog.isAllowedUrl("https://www.modelscope.cn:443/models/a/b"))
        assertFalse(ModelScopeCatalog.isAllowedUrl("https://modelscope.cn/models/a/b\r\nX-Evil: yes"))
        assertFalse(ModelScopeCatalog.isAllowedUrl("https://modelscope.cn/models/a b"))
    }

    @Test fun fileParserSelectsOnlyPthAndIndexAndParsesCommonFields() {
        val sha = "A".repeat(64)
        val json = JSONObject().put("Data", JSONObject().put("Files", JSONArray()
            .put(JSONObject().put("Path", "weights/voice.pth").put("Size", "1024").put("Sha256", sha))
            .put(JSONObject().put("Name", "weights/voice.index").put("sizeBytes", 2048).put("DownloadUrl", "https://www.modelscope.cn/files/voice.index"))
            .put(JSONObject().put("Path", "README.md").put("Size", 10))))
        val result = ModelScopeCatalog.parseRepoFiles(json.toString(), "alice", "voice")
        assertTrue(result.issues.toString(), result.issues.isEmpty())
        assertEquals(2, result.files.size)
        assertEquals(ModelScopeCatalog.FileKind.PTH, result.files[0].kind)
        assertEquals(1024L, result.files[0].sizeBytes)
        assertEquals(sha.lowercase(), result.files[0].sha256)
        assertEquals("voice.pth", result.files[0].name)
        assertEquals(ModelScopeCatalog.FileKind.INDEX, result.files[1].kind)
        assertEquals("https://www.modelscope.cn/files/voice.index", result.files[1].downloadUrl)
    }

    /** 魔搭真实返回的字段和顺序：Name 只有文件名，而且写在 Path 前面。 */
    private val realFileKeys = listOf(
        "CommitMessage", "CommittedDate", "CommitterName", "InCheck", "IsLFS", "Mode",
        "Name", "Path", "Revision", "Sha256", "Size", "Type",
    )

    private fun realFile(path: String, sha: String, size: Long = 1_024L) =
        """{"CommitMessage":"","CommittedDate":0,"CommitterName":"","InCheck":false,"IsLFS":true,"Mode":"33188",""" +
            """"Name":"${path.substringAfterLast('/')}","Path":"$path","Revision":"","Sha256":"$sha","Size":$size,"Type":"blob"}"""

    @Test fun theFullPathWinsOverTheBareNameWhateverOrderTheServerWritesThem() {
        val names = listOf("path", "filePath", "file_path", "name", "Key")
        assertEquals("Path", ModelScopeCatalog.pickKey(realFileKeys.iterator(), names))
        assertEquals("Path", ModelScopeCatalog.pickKey(realFileKeys.reversed().iterator(), names))
        assertEquals("没有路径才退到文件名", "Name", ModelScopeCatalog.pickKey((realFileKeys - "Path").iterator(), names))
        assertNull(ModelScopeCatalog.pickKey(listOf("Size", "Type").iterator(), names))
    }

    /** 回归：YinLai/yinlai-rvc-voices 四个文件夹里都叫 model.pth / model.index，打开就闪退，子目录里的文件也下不了。 */
    @Test fun sameNamedFilesInDifferentFoldersStayApartAndKeepTheirOwnAddressAndHash() {
        val folders = listOf("female_bright", "female_gentle", "male_deep", "male_young")
        val paths = folders.flatMap { listOf("$it/model.index", "$it/model.pth") }
        fun sha(path: String) = Integer.toHexString(paths.indexOf(path) + 1).repeat(64)
        val json = """{"Code":200,"Data":{"Files":[${paths.joinToString(",") { realFile(it, sha(it)) }}]},"Success":true}"""
        val files = ModelHubNetwork.parseModelScopeFilesBounded(json, "YinLai", "yinlai-rvc-voices", "master").files
        assertEquals("列表拿它当 key，必须个个不同", paths, files.map { it.metadata.path })
        for (file in files) {
            val path = file.metadata.path
            assertEquals("https://modelscope.cn/models/YinLai/yinlai-rvc-voices/resolve/master/$path", file.metadata.downloadUrl)
            assertEquals("没有校验值就不让下载", sha(path), file.sha256)
        }
        val deep = files.single { it.metadata.path == "male_deep/model.pth" }
        assertEquals("索引配同一个文件夹里的那份", "male_deep/model.index", ModelScopeSelectionPolicy.siblingIndexes(files, whole = true)[deep.metadata.path]?.metadata?.path)
    }

    @Test fun aPathListedTwiceShowsUpOnce() {
        val a = "a".repeat(64)
        val json = """{"Data":{"Files":[${realFile("x/model.pth", a)},${realFile("x/model.pth", a)},${realFile("y/model.pth", a)}]}}"""
        assertEquals(listOf("x/model.pth", "y/model.pth"), ModelHubNetwork.parseModelScopeFilesBounded(json, "a", "b", "master").files.map { it.metadata.path })
    }

    @Test fun fileParserSupportsDirectArrayEnvelope() {
        val result = ModelScopeCatalog.parseRepoFiles(
            """{"files":[{"path":"model.pth","size":1}]}""", "user", "repo",
        )
        assertEquals(1, result.files.size)
        assertTrue(result.rejected.isEmpty())
    }

    @Test fun unsafeAbsoluteTraversalAndBackslashPathsAreRejected() {
        listOf("/tmp/evil.pth", "../evil.pth", "a/../../evil.index", "C:/evil.pth", "a\\..\\evil.pth")
            .forEach { assertNull("must reject $it", ModelScopeCatalog.normalizeSafePath(it)) }
        assertEquals("nested/model.pth", ModelScopeCatalog.normalizeSafePath("nested/model.pth"))
    }

    @Test fun percentEncodedTraversalPathIsRejected() {
        assertNull(ModelScopeCatalog.normalizeSafePath("%2e%2e/evil.pth"))
        assertNull(ModelScopeCatalog.normalizeSafePath("folder/%2E%2E/evil.index"))
    }

    @Test fun fileSizeMustBePositiveAndAtMostTwoGiB() {
        val files = JSONArray()
            .put(JSONObject().put("path", "zero.pth").put("size", 0))
            .put(JSONObject().put("path", "huge.pth").put("size", ModelScopeCatalog.MAX_FILE_BYTES + 1))
            .put(JSONObject().put("path", "ok.index").put("size", ModelScopeCatalog.MAX_FILE_BYTES))
        val result = ModelScopeCatalog.parseRepoFiles(JSONObject().put("files", files).toString(), "a", "b")
        assertEquals(listOf("ok.index"), result.files.map { it.path })
        assertEquals(2, result.rejected.size)
        assertEquals(ModelScopeCatalog.MAX_FILE_BYTES, result.files.single().sizeBytes)
    }

    @Test fun externalDownloadUrlIsRejectedEvenForValidRepoPath() {
        val json = """{"files":[{"path":"voice.pth","size":100,"url":"https://evil.example/voice.pth"}]}"""
        val result = ModelScopeCatalog.parseRepoFiles(json, "alice", "voice")
        assertTrue(result.files.isEmpty())
        assertEquals(1, result.rejected.size)
        assertTrue(result.rejected.single().contains("URL不安全"))
    }

    @Test fun parsesObservedModelScopeLfsFileMetadata() {
        val sha = "bcc3f4de74f87e102358db704c0fb75fc700fd8f44f491494287cc0b071a1dfe"
        val json = """{"Code":200,"Success":true,"Data":{"Files":[{"Name":"FeiyuVoice-RVC-v1.pth","Path":"FeiyuVoice-RVC-v1.pth","Size":55191150,"IsLFS":true,"Sha256":"$sha","Revision":"f036cc1fc081677303265ae6fc1e5a59e241f9fd"}]}}"""
        val result = ModelScopeCatalog.parseRepoFiles(json, "Esmerubphire", "FeiyuVoice-RVC")
        assertTrue(result.issues.toString(), result.issues.isEmpty())
        val file = result.files.single()
        assertEquals(55_191_150L, file.sizeBytes)
        assertEquals(sha, file.sha256)
        assertEquals("https://modelscope.cn/models/Esmerubphire/FeiyuVoice-RVC/resolve/master/FeiyuVoice-RVC-v1.pth", file.downloadUrl)
    }

    @Test fun parsesThreeThousandModelFilesWithinRaisedBound() {
        val files = JSONArray()
        repeat(3_000) { index ->
            files.put(JSONObject().put("Path", "voices/voice-$index.pth").put("Size", 1024 + index).put("Sha256", "a".repeat(64)))
        }
        val result = ModelScopeCatalog.parseRepoFiles(JSONObject().put("Code", 200).put("Data", JSONObject().put("Files", files)).toString(), "aihobbyist", "RVC_Model_Collection")
        assertTrue(result.issues.toString(), result.issues.isEmpty())
        assertEquals(3_000, result.files.size)
        assertEquals("voices/voice-2999.pth", result.files.last().path)
    }

    @Test fun malformedOrWrongLengthFileHashIsNotTrusted() {
        val json = """{"files":[{"path":"voice.pth","size":100,"hash":"not-a-sha"},{"path":"voice.index","size":100,"oid":"${"b".repeat(63)}"}]}"""
        val result = ModelScopeCatalog.parseRepoFiles(json, "alice", "voice")
        assertEquals(2, result.files.size)
        assertTrue(result.files.all { it.sha256 == null })
    }

    @Test fun fileListCountIsBounded() {
        val entries = JSONArray()
        repeat(ModelScopeCatalog.MAX_FILES + 1) { entries.put(JSONObject().put("path", "f$it.pth").put("size", 1)) }
        val result = ModelScopeCatalog.parseRepoFiles(JSONObject().put("files", entries).toString(), "a", "b")
        assertTrue(result.files.isEmpty())
        assertTrue(result.issues.single().contains("上限"))
    }
}
