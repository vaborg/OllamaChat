package com.examples.ollamagui

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Base64
import java.util.concurrent.TimeUnit

class GitHubException(val code: Int, message: String) : IOException(message)

/** Minimal GitHub REST client for summaries. Blocking: call from Dispatchers.IO.
 *  Failures throw [GitHubException] with a message fit for the status line. */
class GitHubClient(private val http: OkHttpClient = defaultHttp()) {

    /** full_name of the repos the token can see, most recently updated first. */
    fun listRepos(token: String): List<String> {
        val url = API.newBuilder().addPathSegments("user/repos")
            .addQueryParameter("per_page", "100")
            .addQueryParameter("sort", "updated")
            .build()
        val arr = JSONArray(send(get(url, token)))
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("full_name") }
            .filter { it.isNotEmpty() }
    }

    /** Create [path] with [content]; the commit message is [message]. */
    fun putFile(cfg: GitHubConfig, path: String, content: String, message: String) {
        val req = builder(contentsUrl(cfg, path), cfg.token)
            .put(putBody(content, message).toRequestBody(JSON))
            .build()
        send(req)
    }

    /** File names in [dir]; empty if the folder does not exist yet. */
    fun listDir(cfg: GitHubConfig, dir: String): List<String> {
        val body = try {
            send(get(contentsUrl(cfg, dir), cfg.token))
        } catch (e: GitHubException) {
            if (e.code != 404) throw e
            // 404 means either "no folder yet" or "no such repo": tell them apart.
            send(get(repoUrl(cfg).build(), cfg.token))
            return emptyList()
        }
        val arr = JSONArray(body)
        return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
            .filter { it.optString("type") == "file" }
            .map { it.optString("name") }
    }

    /** Raw text of [path]. */
    fun readFile(cfg: GitHubConfig, path: String): String {
        val req = builder(contentsUrl(cfg, path), cfg.token)
            .header("Accept", "application/vnd.github.raw")
            .get()
            .build()
        return send(req)
    }

    // ---- plumbing -----------------------------------------------------------

    private fun repoUrl(cfg: GitHubConfig): HttpUrl.Builder {
        val repo = fullRepo(cfg.login, cfg.repo)
            ?: throw GitHubException(0, "Set up GitHub (⋮ → GitHub…)")
        return API.newBuilder().addPathSegment("repos").addPathSegments(repo)
    }

    private fun contentsUrl(cfg: GitHubConfig, path: String): HttpUrl =
        repoUrl(cfg).addPathSegment("contents").addPathSegments(path).build()

    private fun builder(url: HttpUrl, token: String): Request.Builder =
        Request.Builder().url(url)
            .header("Authorization", "Bearer ${token.trim()}")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")

    private fun get(url: HttpUrl, token: String): Request = builder(url, token).get().build()

    private fun send(req: Request): String =
        http.newCall(req).execute().use { resp ->
            if (!resp.isSuccessful) throw GitHubException(resp.code, errorText(resp.code))
            resp.body?.string().orEmpty()
        }

    companion object {
        private val API = "https://api.github.com/".toHttpUrl()
        private val JSON = "application/json".toMediaType()

        private fun defaultHttp() = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(60, TimeUnit.SECONDS)
            .build()

        /** "owner/name" from "name" (owner = login), "owner/name" or a
         *  github.com URL; null if it can't be formed. */
        fun fullRepo(login: String, repo: String): String? {
            var r = repo.trim().trimEnd('/').removeSuffix(".git")
            if (r.contains("github.com/")) r = r.substringAfter("github.com/")
            r = r.trim('/')
            if (r.isEmpty()) return null
            val parts = r.split('/')
            if (parts.size >= 2) {
                return if (parts[0].isNotEmpty() && parts[1].isNotEmpty()) "${parts[0]}/${parts[1]}" else null
            }
            val owner = login.trim()
            return if (owner.isEmpty()) null else "$owner/$r"
        }

        /** Body of the "create a file" call: base64 UTF-8 content + commit message. */
        fun putBody(content: String, message: String): String =
            JSONObject()
                .put("message", message)
                .put("content", Base64.getEncoder().encodeToString(content.toByteArray(Charsets.UTF_8)))
                .toString()

        fun errorText(code: Int): String = when (code) {
            401 -> "GitHub: bad or expired token"
            403 -> "GitHub: token has no write access to this repo"
            404 -> "GitHub: repo not found or no access"
            422 -> "GitHub: file already exists"
            else -> "GitHub: HTTP $code"
        }
    }
}
