package com.aharou.feature.git.domain

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GitCloneCommandTest {

    @Test
    fun buildCloneGitPrefixArgs_directAndFastFail() {
        assertArrayEquals(emptyArray<String>(), buildCloneGitPrefixArgs("https://github.com/user/repo.git"))

        val args = buildCloneGitPrefixArgs(
            originUrl = "https://github.com/user/repo.git",
            cloneUrl = "https://gh-proxy.org/https://github.com/user/repo.git",
            fastFailNetwork = true,
        )
        assertArrayEquals(
            arrayOf(
                "-c", "credential.helper=",
                "-c", "http.connectTimeout=10",
                "-c", "http.lowSpeedLimit=131072",
                "-c", "http.lowSpeedTime=10",
            ),
            args
        )
    }

    @Test
    fun buildInPlaceCloneScript_respectsShallowAndFullModes() {
        val shallow = GitHubCloneMirrors.buildInPlaceCloneScript(
            originUrl = "https://github.com/user/repo.git",
            cloneUrl = "https://gh-proxy.org/https://github.com/user/repo.git",
            mode = CloneMode.SHALLOW,
            fastFailNetwork = true,
            quoteArg = { it },
        )
        assertTrue(shallow.contains("fetch --progress --depth 1"))
        assertTrue(shallow.contains("credential.helper="))
        assertFalse(shallow.contains(".aharou_clone_tmp"))

        val full = GitHubCloneMirrors.buildInPlaceCloneScript(
            originUrl = "https://github.com/user/repo.git",
            cloneUrl = "https://github.com/user/repo.git",
            mode = CloneMode.FULL,
            fastFailNetwork = false,
            quoteArg = { it },
        )
        assertFalse(full.contains("--depth 1"))
        assertTrue(full.contains("+refs/heads/*:refs/remotes/origin/*"))
    }
}
