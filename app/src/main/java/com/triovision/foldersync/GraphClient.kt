package com.triovision.foldersync

import android.content.ContentResolver
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.source
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream

enum class FolderState { EXISTS, MISSING, IS_FILE }

class GraphException(message: String) : IOException(message)

/**
 * Talks to Microsoft Graph (OneDrive). Files are streamed straight from the phone to
 * OneDrive - nothing is copied or cached locally.
 */
class GraphClient(private val http: OkHttpClient, private val auth: AuthManager) {

    companion object {
        private const val BASE = "https://graph.microsoft.com/v1.0"
        private const val SIMPLE_LIMIT = 4_000_000L        // <= 4 MB: single PUT
        private const val CHUNK = 320 * 1024 * 16          // 5 MiB, multiple of 320 KiB (Graph rule)
        private const val MAX_RETRIES = 5
        private val OCTET = "application/octet-stream".toMediaType()
        private val JSON = "application/json".toMediaType()
    }

    // ---------------- public API ----------------

    suspend fun me(): String = withContext(Dispatchers.IO) {
        execute { t -> Request.Builder().url("$BASE/me").header("Authorization", "Bearer $t").build() }.use { r ->
            if (!r.isSuccessful) throw GraphException(errorOf(r))
            val j = JSONObject(r.body!!.string())
            j.optString("displayName").ifEmpty { j.optString("userPrincipalName") }
        }
    }

    suspend fun checkFolder(path: String): FolderState = withContext(Dispatchers.IO) {
        val enc = encodePath(path)
        val url = if (enc.isEmpty()) "$BASE/me/drive/root" else "$BASE/me/drive/root:/$enc"
        execute { t -> Request.Builder().url(url).header("Authorization", "Bearer $t").build() }.use { r ->
            when {
                r.code == 404 -> FolderState.MISSING
                !r.isSuccessful -> throw GraphException(errorOf(r))
                JSONObject(r.body!!.string()).has("folder") -> FolderState.EXISTS
                else -> FolderState.IS_FILE
            }
        }
    }

    /** Upload one file. [remotePath] is e.g. "Documents/Site1/img/photo.jpg". */
    suspend fun uploadFile(
        resolver: ContentResolver,
        uri: Uri,
        size: Long,
        remotePath: String,
        onBytes: (Long) -> Unit
    ) = withContext(Dispatchers.IO) {
        if (size <= SIMPLE_LIMIT) uploadSmall(resolver, uri, size, remotePath, onBytes)
        else uploadLarge(resolver, uri, size, remotePath, onBytes)
    }

    // ---------------- uploads ----------------

    private suspend fun uploadSmall(resolver: ContentResolver, uri: Uri, size: Long, remotePath: String, onBytes: (Long) -> Unit) {
        val url = "$BASE/me/drive/root:/${encodePath(remotePath)}:/content"
        execute { t ->
            Request.Builder().url(url).header("Authorization", "Bearer $t")
                .put(StreamBody(resolver, uri, size)).build()
        }.use { r ->
            if (!r.isSuccessful) throw GraphException(errorOf(r))
        }
        onBytes(size)
    }

    private suspend fun uploadLarge(resolver: ContentResolver, uri: Uri, size: Long, remotePath: String, onBytes: (Long) -> Unit) {
        val sessionBody = """{"item":{"@microsoft.graph.conflictBehavior":"replace"}}""".toRequestBody(JSON)
        val sessionUrl = "$BASE/me/drive/root:/${encodePath(remotePath)}:/createUploadSession"
        val uploadUrl = execute { t ->
            Request.Builder().url(sessionUrl).header("Authorization", "Bearer $t").post(sessionBody).build()
        }.use { r ->
            if (!r.isSuccessful) throw GraphException(errorOf(r))
            JSONObject(r.body!!.string()).getString("uploadUrl")
        }

        try {
            val input = resolver.openInputStream(uri) ?: throw GraphException("Cannot open file")
            input.use { ins ->
                val buf = ByteArray(CHUNK)
                var offset = 0L
                while (offset < size) {
                    val len = minOf(CHUNK.toLong(), size - offset).toInt()
                    readFully(ins, buf, len)
                    val range = "bytes $offset-${offset + len - 1}/$size"
                    // Upload-session URLs are pre-authorized: no Authorization header.
                    execute(authed = false) {
                        Request.Builder().url(uploadUrl).header("Content-Range", range)
                            .put(buf.toRequestBody(OCTET, 0, len)).build()
                    }.use { r ->
                        if (r.code != 200 && r.code != 201 && r.code != 202) throw GraphException(errorOf(r))
                    }
                    offset += len
                    onBytes(len.toLong())
                }
            }
        } catch (e: Throwable) {
            try { http.newCall(Request.Builder().url(uploadUrl).delete().build()).execute().close() } catch (_: Exception) {}
            throw e
        }
    }

    // ---------------- helpers ----------------

    /** Runs a request with token refresh on 401 and retry/back-off on 429, 5xx and network errors. */
    private suspend fun execute(authed: Boolean = true, build: (token: String?) -> Request): Response {
        var attempt = 0
        while (true) {
            val token = if (authed) auth.accessToken() else null
            val resp: Response = try {
                http.newCall(build(token)).execute()
            } catch (e: IOException) {
                if (attempt >= MAX_RETRIES) throw e
                attempt++
                delay(backoff(attempt))
                continue
            }
            if (authed && resp.code == 401 && attempt < MAX_RETRIES) {
                resp.close(); auth.forceRefresh(); attempt++
                continue
            }
            if ((resp.code == 429 || resp.code in 500..599) && attempt < MAX_RETRIES) {
                val wait = resp.header("Retry-After")?.toLongOrNull()?.times(1000) ?: backoff(attempt + 1)
                resp.close(); attempt++
                delay(wait)
                continue
            }
            return resp
        }
    }

    private fun backoff(n: Int): Long = minOf(30_000L, 1000L * (1L shl n))

    private fun errorOf(r: Response): String {
        val text = r.body?.string().orEmpty()
        val msg = try { JSONObject(text).getJSONObject("error").optString("message") } catch (_: Exception) { "" }
        return "HTTP ${r.code}: ${msg.ifEmpty { text.take(200) }}"
    }

    private fun encodePath(p: String): String =
        p.split('/').filter { it.isNotEmpty() }.joinToString("/") { Uri.encode(it) }

    private fun readFully(ins: InputStream, buf: ByteArray, len: Int) {
        var read = 0
        while (read < len) {
            val n = ins.read(buf, read, len - read)
            if (n < 0) throw IOException("Unexpected end of file")
            read += n
        }
    }

    private class StreamBody(
        private val resolver: ContentResolver,
        private val uri: Uri,
        private val length: Long
    ) : RequestBody() {
        override fun contentType() = OCTET
        override fun contentLength() = length
        override fun writeTo(sink: BufferedSink) {
            val ins = resolver.openInputStream(uri) ?: throw IOException("Cannot open file")
            ins.use { sink.writeAll(it.source()) }
        }
    }
}
