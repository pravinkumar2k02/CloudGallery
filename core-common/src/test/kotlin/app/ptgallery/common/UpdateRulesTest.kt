package app.ptgallery.common

import app.ptgallery.common.update.AppVersion
import app.ptgallery.common.update.ReleaseAsset
import app.ptgallery.common.update.UpdateRules
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateRulesTest {

    private fun version(text: String) = AppVersion.parse(text) ?: error("not a version: $text")

    private fun asset(name: String, size: Long = 50_000_000) = ReleaseAsset(name, size, "https://api.github.com/x/$name", null)

    @Test
    fun `versions are ordered numerically, not as text`() {
        assertTrue(version("1.10.0") > version("1.9.9"))
        assertTrue(version("v2.0") > version("1.99.99"))
        assertEquals(version("1.8"), version("v1.8.0"))
        assertTrue(version("1.8.0") > version("1.8.0-rc1"))
        assertTrue(version("1.8.0-rc2") > version("1.8.0-rc1"))
        assertTrue(version("1.8.1-rc1") > version("1.8.0"))
    }

    @Test
    fun `things that are not versions are rejected`() {
        listOf("", "latest", "1..2", "1.2.3.4.5", "v", "1.x", "1.2.3-é", "99999999999.0", "../../1.0").forEach {
            assertNull(it, AppVersion.parse(it))
        }
    }

    @Test
    fun `only a later release is an update`() {
        assertTrue(UpdateRules.isNewer("1.7.0", version("v1.8.0")))
        assertFalse(UpdateRules.isNewer("1.8.0", version("v1.8.0")))
        assertFalse(UpdateRules.isNewer("1.9.0", version("v1.8.0")))
        assertFalse(UpdateRules.isNewer("1.8.0-debug", version("v1.8.0")))
        assertTrue(UpdateRules.isNewer("1.7.0-debug", version("v1.8.0")))
        assertFalse(UpdateRules.isNewer("not a version", version("v9.0.0")))
    }

    @Test
    fun `the release apk is chosen and debug or unsigned builds never are`() {
        val v = version("1.8.0")
        assertEquals(
            "CloudGallery-1.8.0.apk",
            UpdateRules.pickApk(listOf(asset("notes.txt"), asset("CloudGallery-1.8.0.apk"), asset("CloudGallery-Windows-1.8.0-portable.zip")), v)?.name,
        )
        assertNull(UpdateRules.pickApk(listOf(asset("app-debug.apk"), asset("app-release-unsigned.apk")), v))
        assertNull(UpdateRules.pickApk(listOf(asset("tiny.apk", size = 10)), v))
        assertNull(UpdateRules.pickApk(listOf(asset("huge.apk", size = 10L * 1024 * 1024 * 1024)), v))
        assertEquals("b-1.8.0.apk", UpdateRules.pickApk(listOf(asset("a.apk"), asset("b-1.8.0.apk")), v)?.name)
        // Two equally good candidates: refuse to guess.
        assertNull(UpdateRules.pickApk(listOf(asset("a.apk"), asset("b.apk")), v))
    }

    @Test
    fun `digests are read in GitHub's format only when well formed`() {
        val hex = "ab".repeat(32)
        assertEquals(hex, UpdateRules.digestOf("sha256:$hex"))
        assertEquals(hex, UpdateRules.digestOf(hex.uppercase()))
        assertNull(UpdateRules.digestOf(null))
        assertNull(UpdateRules.digestOf("sha1:" + "ab".repeat(20)))
        assertNull(UpdateRules.digestOf("sha256:" + "zz".repeat(32)))
        assertNull(UpdateRules.digestOf("sha256:abcd"))
    }

    @Test
    fun `only GitHub over HTTPS is contacted`() {
        assertTrue(UpdateRules.isTrustedUrl("https://api.github.com/repos/o/r/releases/latest"))
        assertTrue(UpdateRules.isTrustedUrl("https://github.com/o/r/releases/download/v1/a.apk"))
        assertTrue(UpdateRules.isTrustedUrl("https://objects.githubusercontent.com/github-production-release-asset/1?X=1"))
        assertTrue(UpdateRules.isTrustedUrl("https://release-assets.githubusercontent.com/a/b"))
        listOf(
            "http://api.github.com/repos",
            "https://evil.example/api.github.com",
            "https://api.github.com.evil.example/x",
            "https://githubusercontent.com.evil.example/x",
            "https://user:pw@api.github.com/x",
            "https://api.github.com:8443/x",
            "ftp://github.com/x",
            "file:///sdcard/a.apk",
            "not a url",
            "",
        ).forEach { assertFalse(it, UpdateRules.isTrustedUrl(it)) }
    }

    @Test
    fun `an update must be signed by exactly the installed keys`() {
        assertTrue(UpdateRules.sameSigners(setOf("AA11"), setOf("aa11")))
        assertFalse(UpdateRules.sameSigners(setOf("aa11"), setOf("bb22")))
        assertFalse(UpdateRules.sameSigners(setOf("aa11"), setOf("aa11", "bb22")))
        assertFalse(UpdateRules.sameSigners(setOf("aa11", "bb22"), setOf("aa11")))
        assertFalse(UpdateRules.sameSigners(emptySet(), emptySet()))
        assertFalse(UpdateRules.sameSigners(setOf("aa11"), emptySet()))
    }

    @Test
    fun `access tokens are accepted only in GitHub's character set`() {
        assertTrue(UpdateRules.isPlausibleToken("github_pat_" + "A1b2C3d4E5".repeat(6)))
        assertTrue(UpdateRules.isPlausibleToken("ghp_" + "x".repeat(36)))
        listOf(
            "", "short", "ghp_" + "x".repeat(300), "ghp_" + "x".repeat(30) + "\r\nX-Evil: 1",
            "ghp_ " + "x".repeat(30), "ghp_" + "x".repeat(30) + "é", "ghp_" + "x".repeat(30) + "\n",
        ).forEach { assertFalse(it, UpdateRules.isPlausibleToken(it)) }
    }

    @Test
    fun `long release notes are cut at a line end`() {
        assertEquals("short", UpdateRules.shortNotes("  short \r\n"))
        val long = (1..400).joinToString("\n") { "line number $it" }
        val cut = UpdateRules.shortNotes(long)
        assertTrue(cut.length < 1600)
        assertTrue(cut.endsWith("…"))
        assertTrue(cut.removeSuffix("\n…").lines().last().startsWith("line number "))
        assertEquals("", UpdateRules.shortNotes(null))
    }
}
