package com.rvc.app

import org.junit.Assert.*
import org.junit.Test

class GitHubModelSourceTest {
    @Test fun defaultRepositoryBuildsRawCatalogUrl() {
        val source = GitHubModelSource.fromRepository("weijievpl/whale-vc-models")!!
        assertEquals("https://raw.githubusercontent.com/weijievpl/whale-vc-models/main/catalog.json", source.catalogUrl)
    }

    @Test fun repositorySupportsNestedCatalogPath() {
        assertEquals("https://raw.githubusercontent.com/a/b/dev/catalog/voices.json", GitHubModelSource.fromRepository("a/b", "dev", "catalog/voices.json")!!.catalogUrl)
    }

    @Test fun repositoryRequiresExactlyOwnerAndRepo() {
        assertNull(GitHubModelSource.fromRepository("owner/repo/extra"))
        assertNull(GitHubModelSource.fromRepository("repo"))
    }

    @Test fun repositoryRejectsTraversalAndInvalidSegments() {
        assertNull(GitHubModelSource.fromRepository("../repo"))
        assertNull(GitHubModelSource.fromRepository("owner/repo", path = "../catalog.json"))
        assertNull(GitHubModelSource.fromRepository("owner/repo", branch = "main/../evil"))
    }

    @Test fun catalogPathMustBeJson() {
        assertNull(GitHubModelSource.fromRepository("owner/repo", path = "model.pth"))
    }

    @Test fun acceptsValidRawGitHubCatalogUrl() {
        val result = GitHubModelSource.fromRawCatalogUrl("https://raw.githubusercontent.com/owner/repo/main/catalog.json")
        assertEquals("owner/repo", result?.displayName)
    }

    @Test fun rawUrlRejectsOtherHostsAndSchemes() {
        assertNull(GitHubModelSource.fromRawCatalogUrl("http://raw.githubusercontent.com/o/r/main/catalog.json"))
        assertNull(GitHubModelSource.fromRawCatalogUrl("https://evil.example/o/r/main/catalog.json"))
    }

    @Test fun rawUrlRejectsCredentialsPortQueryAndFragment() {
        assertNull(GitHubModelSource.fromRawCatalogUrl("https://user@raw.githubusercontent.com/o/r/main/catalog.json"))
        assertNull(GitHubModelSource.fromRawCatalogUrl("https://raw.githubusercontent.com:443/o/r/main/catalog.json"))
        assertNull(GitHubModelSource.fromRawCatalogUrl("https://raw.githubusercontent.com/o/r/main/catalog.json?x=1"))
        assertNull(GitHubModelSource.fromRawCatalogUrl("https://raw.githubusercontent.com/o/r/main/catalog.json#x"))
    }

    @Test fun rawUrlRejectsPathTraversal() {
        assertNull(GitHubModelSource.fromRawCatalogUrl("https://raw.githubusercontent.com/o/r/main/%2e%2e/catalog.json"))
        assertNull(GitHubModelSource.fromRawCatalogUrl("https://raw.githubusercontent.com/o/r/main/a/../catalog.json"))
    }

    @Test fun validateEnsuresConfigMatchesUrl() {
        val good = GitHubModelSource.fromRepository("owner/repo")!!
        assertNotNull(GitHubModelSource.validate(good))
        assertNull(GitHubModelSource.validate(good.copy(owner = "attacker")))
    }
}
