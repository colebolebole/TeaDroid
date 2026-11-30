package app.teadroid.data

import android.util.Base64
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import java.io.File
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class ApiException(val code: Int, message: String) : Exception(message)

private typealias Query = List<Pair<String, String>>

/**
 * Thin client over the Gitea REST API (`/api/v1`).
 * Auth: `Authorization: token <PAT>` (added by an interceptor for requests to the configured host,
 * which also covers avatar/image loads through Coil).
 */
class GiteaApi(private val session: SessionStore, cacheDir: File) {

    val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
        isLenient = true
        explicitNulls = false
        encodeDefaults = true
    }

    private val cache = ApiCache(cacheDir)

    fun clearCache() = cache.clear()

    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        // Allow many parallel requests to the same server so tabs prefetch together over HTTP/2.
        .dispatcher(Dispatcher().apply { maxRequestsPerHost = 16; maxRequests = 64 })
        .connectionPool(ConnectionPool(8, 5, TimeUnit.MINUTES))
        .addInterceptor(Interceptor { chain ->
            val req = chain.request()
            val server = session.serverUrl.toHttpUrlOrNull()
            val token = session.token
            if (server != null && token.isNotBlank() && req.header("Authorization") == null && req.url.host == server.host) {
                chain.proceed(req.newBuilder().header("Authorization", "token $token").build())
            } else {
                chain.proceed(req)
            }
        })
        .build()

    // ------------------------------------------------------------------ plumbing

    private fun buildUrl(path: String, query: Query, server: String): HttpUrl {
        val b = (server.trimEnd('/') + "/api/v1/").toHttpUrl().newBuilder()
        if (path.isNotBlank()) b.addPathSegments(path.trim('/'))
        query.forEach { (k, v) -> b.addQueryParameter(k, v) }
        return b.build()
    }

    fun rawUrl(owner: String, repo: String, path: String, ref: String?): String =
        buildUrl("repos/$owner/$repo/raw/$path", if (ref.isNullOrBlank()) emptyList() else listOf("ref" to ref), session.serverUrl).toString()

    private suspend fun <T> request(
        method: String,
        path: String,
        query: Query = emptyList(),
        body: String? = null,
        headers: Map<String, String> = emptyMap(),
        server: String = session.serverUrl,
        parse: (Response) -> T,
    ): T = withContext(Dispatchers.IO) {
        val rb = Request.Builder().url(buildUrl(path, query, server)).header("Accept", "application/json")
        headers.forEach { (k, v) -> rb.header(k, v) }
        if (method == "GET") rb.get() else rb.method(method, (body ?: "").toRequestBody(JSON))
        val resp = try {
            http.newCall(rb.build()).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw ApiException(0, "Can't reach the server (${e.message ?: "network error"})")
        }
        resp.use { r ->
            if (!r.isSuccessful) throw ApiException(r.code, errorMessage(r.code, r.body.string()))
            parse(r)
        }
    }

    private fun errorMessage(code: Int, text: String): String {
        val msg = runCatching { json.decodeFromString(ErrorBody.serializer(), text).message }.getOrDefault("")
        return when {
            code == 401 -> "Authentication failed. Check your token or password."
            code == 403 -> msg.ifBlank { "You don't have permission to do that." }
            code == 404 -> msg.ifBlank { "Not found." }
            msg.isNotBlank() -> msg
            else -> "Request failed (HTTP $code)"
        }
    }

    /**
     * GET with a stale-while-revalidate cache. Normally hits the network and stores the body;
     * under [CacheOnly] it answers from the cache or throws [CacheMiss].
     */
    private suspend fun <T> cachedGet(path: String, query: Query = emptyList(), parse: (String, Int?) -> T): T {
        val url = buildUrl(path, query, session.serverUrl).toString()
        val key = "${session.serverUrl}|${session.username}|$url"
        if (currentCoroutineContext()[CacheOnly] != null) {
            return withContext(Dispatchers.IO) {
                val e = cache.get(key) ?: throw CacheMiss()
                parse(e.body, e.total)
            }
        }
        return request("GET", path, query) { r ->
            val body = r.body.string()
            val total = r.header("X-Total-Count")?.toIntOrNull()
            val parsed = parse(body, total)
            cache.put(key, body, total)
            parsed
        }
    }

    private suspend fun <T> getOne(path: String, ser: KSerializer<T>, query: Query = emptyList()): T =
        cachedGet(path, query) { body, _ -> json.decodeFromString(ser, body) }

    private suspend fun <T> getList(path: String, ser: KSerializer<T>, query: Query = emptyList()): ListResult<T> =
        cachedGet(path, query) { body, total ->
            ListResult(json.decodeFromString(ListSerializer(ser), body), total)
        }

    private suspend fun send(method: String, path: String, body: String? = null, query: Query = emptyList()) {
        request(method, path, query, body) { }
    }

    private fun paging(page: Int, limit: Int): Query = listOf("page" to page.toString(), "limit" to limit.toString())

    // ------------------------------------------------------------------ auth

    suspend fun verify(server: String, token: String): User =
        request("GET", "user", server = server, headers = mapOf("Authorization" to "token $token")) {
            json.decodeFromString(User.serializer(), it.body.string())
        }

    /** Creates a personal access token with basic auth (optionally with a TOTP code). */
    suspend fun createToken(server: String, username: String, password: String, otp: String?): String {
        val name = "TeaDroid " + System.currentTimeMillis().toString(36)
        val headers = buildMap {
            put("Authorization", Credentials.basic(username, password))
            if (!otp.isNullOrBlank()) put("X-GITEA-OTP", otp)
        }
        val body = json.encodeToString(CreateAccessTokenBody.serializer(), CreateAccessTokenBody(name, listOf("all")))
        return request("POST", "users/$username/tokens", body = body, headers = headers, server = server) {
            json.decodeFromString(AccessToken.serializer(), it.body.string()).sha1
        }
    }

    suspend fun me(): User = getOne("user", User.serializer())
    suspend fun user(name: String): User = getOne("users/$name", User.serializer())
    suspend fun version(): String = getOne("version", VersionInfo.serializer()).version

    // ------------------------------------------------------------------ profile & follows

    suspend fun userSettings(): UserSettings = getOne("user/settings", UserSettings.serializer())

    suspend fun updateSettings(settings: UserSettings): UserSettings =
        request("PATCH", "user/settings", body = json.encodeToString(UserSettings.serializer(), settings)) {
            json.decodeFromString(UserSettings.serializer(), it.body.string())
        }

    /** [base64] is the raw image bytes, base64-encoded without line breaks. */
    suspend fun setAvatar(base64: String) =
        send("POST", "user/avatar", json.encodeToString(AvatarBody.serializer(), AvatarBody(base64)))

    suspend fun removeAvatar() = send("DELETE", "user/avatar")

    suspend fun followers(name: String, isMe: Boolean, page: Int, limit: Int) =
        getList(if (isMe) "user/followers" else "users/$name/followers", User.serializer(), paging(page, limit))

    suspend fun following(name: String, isMe: Boolean, page: Int, limit: Int) =
        getList(if (isMe) "user/following" else "users/$name/following", User.serializer(), paging(page, limit))

    suspend fun isFollowing(name: String): Boolean =
        try {
            request("GET", "user/following/$name") { true }
        } catch (e: ApiException) {
            if (e.code == 404) false else throw e
        }

    suspend fun setFollowing(name: String, follow: Boolean) =
        send(if (follow) "PUT" else "DELETE", "user/following/$name")

    // ------------------------------------------------------------------ repos

    suspend fun myRepos(page: Int, limit: Int) = getList("user/repos", Repo.serializer(), paging(page, limit))
    suspend fun starredRepos(page: Int, limit: Int) = getList("user/starred", Repo.serializer(), paging(page, limit))
    suspend fun userRepos(name: String, page: Int, limit: Int) =
        getList("users/$name/repos", Repo.serializer(), paging(page, limit))

    suspend fun repo(owner: String, name: String): Repo = getOne("repos/$owner/$name", Repo.serializer())

    suspend fun searchRepos(q: String, page: Int, limit: Int): ListResult<Repo> =
        cachedGet("repos/search", listOf("q" to q, "sort" to "updated", "order" to "desc") + paging(page, limit)) { body, total ->
            ListResult(json.decodeFromString(RepoSearchResult.serializer(), body).data, total)
        }

    suspend fun searchUsers(q: String, page: Int, limit: Int): ListResult<User> =
        cachedGet("users/search", listOf("q" to q) + paging(page, limit)) { body, total ->
            ListResult(json.decodeFromString(UserSearchResult.serializer(), body).data, total)
        }

    suspend fun createRepo(name: String, description: String, private: Boolean): Repo =
        request(
            "POST", "user/repos",
            body = json.encodeToString(CreateRepoBody.serializer(), CreateRepoBody(name, description, private, true)),
        ) { json.decodeFromString(Repo.serializer(), it.body.string()) }

    suspend fun isStarred(owner: String, name: String): Boolean =
        try {
            request("GET", "user/starred/$owner/$name") { true }
        } catch (e: ApiException) {
            if (e.code == 404) false else throw e
        }

    suspend fun setStarred(owner: String, name: String, starred: Boolean) =
        send(if (starred) "PUT" else "DELETE", "user/starred/$owner/$name")

    suspend fun branches(owner: String, name: String): List<Branch> =
        getList("repos/$owner/$name/branches", Branch.serializer(), paging(1, 100)).items

    suspend fun commits(owner: String, name: String, ref: String?, page: Int, limit: Int): ListResult<Commit> =
        getList(
            "repos/$owner/$name/commits", Commit.serializer(),
            buildList {
                if (!ref.isNullOrBlank()) add("sha" to ref)
                add("stat" to "false"); add("verification" to "false"); add("files" to "false")
                addAll(paging(page, limit))
            },
        )

    suspend fun releases(owner: String, name: String, page: Int, limit: Int) =
        getList("repos/$owner/$name/releases", Release.serializer(), paging(page, limit))

    suspend fun labels(owner: String, name: String): List<Label> =
        getList("repos/$owner/$name/labels", Label.serializer(), paging(1, 100)).items

    // ------------------------------------------------------------------ files

    suspend fun listDir(owner: String, name: String, path: String, ref: String?): List<ContentEntry> {
        val query = if (ref.isNullOrBlank()) emptyList() else listOf("ref" to ref)
        val p = if (path.isBlank()) "repos/$owner/$name/contents" else "repos/$owner/$name/contents/$path"
        return cachedGet(p, query) { text, _ ->
            if (text.trimStart().startsWith("[")) json.decodeFromString(ListSerializer(ContentEntry.serializer()), text)
            else listOf(json.decodeFromString(ContentEntry.serializer(), text))
        }
    }

    /** A text file's raw content (cached; used for READMEs). */
    suspend fun rawText(owner: String, name: String, path: String, ref: String?): String =
        cachedGet(
            "repos/$owner/$name/raw/$path",
            if (ref.isNullOrBlank()) emptyList() else listOf("ref" to ref),
        ) { body, _ -> body }

    suspend fun fileEntry(owner: String, name: String, path: String, ref: String?): ContentEntry =
        getOne(
            "repos/$owner/$name/contents/$path", ContentEntry.serializer(),
            if (ref.isNullOrBlank()) emptyList() else listOf("ref" to ref),
        )

    suspend fun rawBytes(owner: String, name: String, path: String, ref: String?): ByteArray =
        request(
            "GET", "repos/$owner/$name/raw/$path",
            if (ref.isNullOrBlank()) emptyList() else listOf("ref" to ref),
            headers = mapOf("Accept" to "*/*"),
        ) { it.body.bytes() }

    fun decodeBase64(content: String): ByteArray = Base64.decode(content, Base64.DEFAULT)

    // ------------------------------------------------------------------ issues & pulls

    suspend fun repoIssues(owner: String, name: String, state: String, page: Int, limit: Int) =
        getList(
            "repos/$owner/$name/issues", Issue.serializer(),
            listOf("state" to state, "type" to "issues") + paging(page, limit),
        )

    suspend fun repoPulls(owner: String, name: String, state: String, page: Int, limit: Int) =
        getList(
            "repos/$owner/$name/pulls", PullRequest.serializer(),
            listOf("state" to state) + paging(page, limit),
        )

    /** Cross-repo issue/PR search. [scope] is one of assigned, created, mentioned, review_requested (or null). */
    suspend fun searchIssues(type: String, state: String, scope: String?, page: Int, limit: Int) =
        getList(
            "repos/issues/search", Issue.serializer(),
            buildList {
                add("type" to type); add("state" to state)
                if (scope != null) add(scope to "true")
                addAll(paging(page, limit))
            },
        )

    suspend fun issue(owner: String, name: String, number: Int): Issue =
        getOne("repos/$owner/$name/issues/$number", Issue.serializer())

    suspend fun pull(owner: String, name: String, number: Int): PullRequest =
        getOne("repos/$owner/$name/pulls/$number", PullRequest.serializer())

    suspend fun comments(owner: String, name: String, number: Int): List<Comment> =
        getList("repos/$owner/$name/issues/$number/comments", Comment.serializer()).items

    suspend fun addComment(owner: String, name: String, number: Int, body: String) =
        send(
            "POST", "repos/$owner/$name/issues/$number/comments",
            json.encodeToString(CommentBody.serializer(), CommentBody(body)),
        )

    suspend fun setIssueState(owner: String, name: String, number: Int, state: String) =
        send(
            "PATCH", "repos/$owner/$name/issues/$number",
            json.encodeToString(EditIssueBody.serializer(), EditIssueBody(state)),
        )

    suspend fun createIssue(owner: String, name: String, title: String, body: String, labels: List<Long>): Issue =
        request(
            "POST", "repos/$owner/$name/issues",
            body = json.encodeToString(CreateIssueBody.serializer(), CreateIssueBody(title, body, labels)),
        ) { json.decodeFromString(Issue.serializer(), it.body.string()) }

    suspend fun mergePull(owner: String, name: String, number: Int, style: String, deleteBranch: Boolean) =
        send(
            "POST", "repos/$owner/$name/pulls/$number/merge",
            json.encodeToString(MergeBody.serializer(), MergeBody(style, deleteBranch)),
        )

    /** Issue + (for PRs) pull details + comments, fetched in parallel. */
    suspend fun issueBundle(owner: String, name: String, number: Int, isPull: Boolean): IssueBundle =
        coroutineScope {
            val issue = async { issue(owner, name, number) }
            val pull = if (isPull) async { pull(owner, name, number) } else null
            val comments = async { comments(owner, name, number) }
            IssueBundle(issue.await(), pull?.await(), comments.await())
        }

    // ------------------------------------------------------------------ activity & notifications

    suspend fun feeds(name: String, page: Int, limit: Int) =
        getList("users/$name/activities/feeds", Activity.serializer(), paging(page, limit))

    suspend fun notifications(all: Boolean, page: Int, limit: Int): ListResult<Notification> =
        getList(
            "notifications", Notification.serializer(),
            buildList {
                if (all) add("all" to "true") else { add("status-types" to "unread"); add("status-types" to "pinned") }
                addAll(paging(page, limit))
            },
        )

    suspend fun unreadCount(): Long = getOne("notifications/new", NotificationCount.serializer()).new

    suspend fun markAllRead() = send("PUT", "notifications")
    suspend fun markRead(id: Long) = send("PATCH", "notifications/threads/$id", query = listOf("to-status" to "read"))

    companion object {
        private val JSON = "application/json; charset=utf-8".toMediaType()
    }
}

data class IssueBundle(val issue: Issue, val pull: PullRequest?, val comments: List<Comment>)

private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) {
            if (!cont.isCancelled) cont.resumeWithException(e)
        }

        override fun onResponse(call: Call, response: Response) {
            cont.resume(response) { _, value, _ -> value.close() }
        }
    })
    cont.invokeOnCancellation { runCatching { cancel() } }
}
