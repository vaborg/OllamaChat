package com.examples.ollamagui

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class GitHubClientTest {

    @Test
    fun fullRepo_forms() {
        assertEquals("me/notes", GitHubClient.fullRepo("me", "notes"))
        assertEquals("org/notes", GitHubClient.fullRepo("me", "org/notes"))
        assertEquals("org/notes", GitHubClient.fullRepo("me", " https://github.com/org/notes.git "))
        assertNull(GitHubClient.fullRepo("", "notes"))
        assertNull(GitHubClient.fullRepo("me", ""))
    }

    @Test
    fun putBody_base64Utf8AndMessage() {
        val o = JSONObject(GitHubClient.putBody("Привет", "Fix Login Bug"))
        assertEquals("Fix Login Bug", o.getString("message"))
        assertEquals(
            "Привет",
            String(Base64.getDecoder().decode(o.getString("content")), Charsets.UTF_8)
        )
    }

    @Test
    fun errorText_known() {
        assertTrue(GitHubClient.errorText(401).contains("token"))
        assertTrue(GitHubClient.errorText(404).contains("not found"))
    }
}
