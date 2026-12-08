package com.triovision.foldersync

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import okio.source
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class FolderState { EXISTS, MISSING, IS_FILE }

data class RemoteImageItem(
    val id: String,
    val name: String,
    val folderPath: String,
    val fullPath: String,
    val size: Long,
    val hash: String
)

class GraphException(message: String) : IOException(message)

/**
 * Talks to Microsoft Graph (OneDrive). Files are streamed straight from the phone to
 * OneDrive - nothing is copied or cached locally.
 */
class GraphClient(private val http: OkHttpClient, private val auth: AuthManager) {

    companion object {
        private const val BASE = "https://graph.microsoft.com/v1.0"
        const val TINY_LIMIT = 8_000_000L                  // < 4 MB: many in parallel
        const val SIMPLE_LIMIT = 60_000_000L               // <= 60 MB: one streaming PUT (fewest round trips)
        private const val CHUNK = 320 * 1024 * 50          // 15.6 MiB chunks above that, multiple of 320 KiB (Graph rule)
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

    /** Create one folder ("a/b/c" creates c inside a/b). Succeeds if it already exists. */
    suspend fun ensureFolder(path: String) = withContext(Dispatchers.IO) {
        val parent = path.substringBeforeLast('/', "")
        val name = path.substringAfterLast('/')
        val enc = encodePath(parent)
        val url = if (enc.isEmpty()) "$BASE/me/drive/root/children" else "$BASE/me/drive/root:/$enc:/children"
        val body = JSONObject().put("name", name).put("folder", JSONObject())
            .put("@microsoft.graph.conflictBehavior", "fail").toString().toRequestBody(JSON)
        execute { t -> Request.Builder().url(url).header("Authorization", "Bearer $t").post(body).build() }.use { r ->
            if (r.code != 409 && !r.isSuccessful) throw GraphException(errorOf(r))
        }
    }

    /**
     * Create up to 20 folders with a single Graph $batch request. All of them must have their
     * parent folder already in place. Anything the batch could not do falls back to [ensureFolder].
     */
    suspend fun ensureFolders(paths: List<String>) = withContext(Dispatchers.IO) {
        if (paths.isEmpty()) return@withContext
        val reqs = JSONArray()
        paths.forEachIndexed { i, path ->
            val parent = path.substringBeforeLast('/', "")
            val name = path.substringAfterLast('/')
            val enc = encodePath(parent)
            val url = if (enc.isEmpty()) "/me/drive/root/children" else "/me/drive/root:/$enc:/children"
            reqs.put(
                JSONObject().put("id", i.toString()).put("method", "POST").put("url", url)
                    .put("headers", JSONObject().put("Content-Type", "application/json"))
                    .put(
                        "body",
                        JSONObject().put("name", name).put("folder", JSONObject())
                            .put("@microsoft.graph.conflictBehavior", "fail")
                    )
            )
        }
        val body = JSONObject().put("requests", reqs).toString().toRequestBody(JSON)
        val retry = ArrayList<String>()
        execute { t -> Request.Builder().url("$BASE/\$batch").header("Authorization", "Bearer $t").post(body).build() }.use { r ->
            if (!r.isSuccessful) throw GraphException(errorOf(r))
            val resp = JSONObject(r.body!!.string()).getJSONArray("responses")
            for (i in 0 until resp.length()) {
                val o = resp.getJSONObject(i)
                val st = o.optInt("status")
                if (st in 200..299 || st == 409) continue
                val idx = o.optString("id").toIntOrNull() ?: continue
                if (idx in paths.indices) retry.add(paths[idx])
            }
        }
        for (p in retry) ensureFolder(p)
    }

    /** File name -> size of the files directly inside [dirPath]; null if it could not be read. */
    suspend fun listRemote(dirPath: String): Map<String, Long>? = withContext(Dispatchers.IO) {
        val out = HashMap<String, Long>()
        val enc = encodePath(dirPath)
        val first = if (enc.isEmpty()) "$BASE/me/drive/root/children" else "$BASE/me/drive/root:/$enc:/children"
        var url: String? = "$first?\$select=name,size,file&\$top=999"
        while (url != null) {
            val u: String = url
            val next: String? = execute { t -> Request.Builder().url(u).header("Authorization", "Bearer $t").build() }.use { r ->
                if (r.code == 404) return@withContext emptyMap<String, Long>()
                if (!r.isSuccessful) return@withContext null
                val j = JSONObject(r.body!!.string())
                val arr = j.optJSONArray("value")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        if (o.has("file")) out[o.getString("name")] = o.optLong("size", -1L)
                    }
                }
                j.optString("@odata.nextLink").ifEmpty { null }
            }
            url = next
        }
        out
    }

    /** Recursively scans [rootPath] and all subfolders in OneDrive for image files. */
    suspend fun scanImagesRecursive(
        rootPath: String,
        onProgress: (foldersScanned: Int, imagesFound: Int) -> Unit = { _, _ -> }
    ): List<RemoteImageItem> = withContext(Dispatchers.IO) {
        val imageExts = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp", "tif", "tiff", "dng", "raw")
        val results = ArrayList<RemoteImageItem>()
        val queue = ArrayDeque<String>()
        val start = normalizeRemotePath(rootPath)
        queue.add(start)
        var foldersScanned = 0

        while (queue.isNotEmpty()) {
            val dir = queue.removeFirst()
            foldersScanned++
            val enc = encodePath(dir)
            val first = if (enc.isEmpty()) "$BASE/me/drive/root/children" else "$BASE/me/drive/root:/$enc:/children"
            var url: String? = "$first?\$select=id,name,size,file,folder&\$top=999"
            while (url != null) {
                val u: String = url
                val next: String? = execute { t -> Request.Builder().url(u).header("Authorization", "Bearer $t").build() }.use { r ->
                    if (r.code == 404) throw GraphException("Folder not found in OneDrive: ${if (dir.isEmpty()) "root" else dir}")
                    if (!r.isSuccessful) throw GraphException(errorOf(r))
                    val j = JSONObject(r.body!!.string())
                    val arr = j.optJSONArray("value")
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val o = arr.getJSONObject(i)
                            val name = o.optString("name")
                            if (name.isEmpty()) continue
                            val childPath = joinPath(dir, name)
                            if (o.has("folder")) {
                                queue.add(childPath)
                            } else if (o.has("file")) {
                                val ext = name.substringAfterLast('.', "").lowercase()
                                val fileObj = o.optJSONObject("file")
                                val mime = fileObj?.optString("mimeType").orEmpty()
                                if (ext in imageExts || mime.startsWith("image/")) {
                                    val hashes = fileObj?.optJSONObject("hashes")
                                    val hash = hashes?.optString("quickXorHash").orEmpty()
                                        .ifEmpty { hashes?.optString("sha256Hash").orEmpty() }
                                        .ifEmpty { hashes?.optString("sha1Hash").orEmpty() }
                                    results.add(
                                        RemoteImageItem(
                                            id = o.getString("id"),
                                            name = name,
                                            folderPath = if (dir.isEmpty()) "OneDrive (root)" else "OneDrive/$dir",
                                            fullPath = "OneDrive/$childPath",
                                            size = o.optLong("size", 0L),
                                            hash = hash
                                        )
                                    )
                                }
                            }
                        }
                    }
                    j.optString("@odata.nextLink").ifEmpty { null }
                }
                url = next
            }
            onProgress(foldersScanned, results.size)
        }
        results
    }

    /** Fetches a small preview Bitmap for an image item in OneDrive. */
    suspend fun fetchThumbnailBitmap(itemId: String): Bitmap? = withContext(Dispatchers.IO) {
        try {
            execute { t ->
                Request.Builder()
                    .url("$BASE/me/drive/items/$itemId/thumbnails/0/medium/content")
                    .header("Authorization", "Bearer $t")
                    .build()
            }.use { r ->
                if (!r.isSuccessful) return@withContext null
                val bytes = r.body?.bytes() ?: return@withContext null
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Deletes a file from OneDrive by item ID. */
    suspend fun deleteItem(itemId: String) = withContext(Dispatchers.IO) {
        execute { t ->
            Request.Builder().url("$BASE/me/drive/items/$itemId").header("Authorization", "Bearer $t").delete().build()
        }.use { r ->
            if (!r.isSuccessful && r.code != 204 && r.code != 404) throw GraphException(errorOf(r))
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
        val url = "$BASE/me/drive/root:/${encodePath(remotePath)}:/content?@microsoft.graph.conflictBehavior=replace"
        // Progress is reported while bytes stream out; a retry first takes back what the failed try counted.
        var counted = 0L
        execute { t ->
            Request.Builder().url(url).header("Authorization", "Bearer $t")
                .put(StreamBody(resolver, uri, size) { n ->
                    if (n < 0) { onBytes(-counted); counted = 0L } else { counted += n; onBytes(n) }
                }).build()
        }.use { r ->
            if (!r.isSuccessful) {
                onBytes(-counted)
                throw GraphException(errorOf(r))
            }
            verifyStored(r.body?.string().orEmpty(), size, remotePath)
        }
    }

    /** OneDrive must answer with the created item; its size has to match what we sent. */
    private fun verifyStored(text: String, expected: Long, remotePath: String) {
        val j = try { JSONObject(text) } catch (_: Exception) { throw GraphException("No confirmation from OneDrive for $remotePath") }
        if (j.optString("id").isEmpty()) throw GraphException("OneDrive did not confirm $remotePath")
        val got = j.optLong("size", -1L)
        if (got != expected) throw GraphException("Size mismatch for $remotePath (sent $expected, OneDrive has $got)")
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
                        if (offset + len >= size) {
                            if (r.code == 202) throw GraphException("OneDrive did not finish $remotePath")
                            verifyStored(r.body?.string().orEmpty(), size, remotePath)
                        }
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
                http.newCall(build(token)).await()
            } catch (e: IOException) {
                if (attempt >= MAX_RETRIES) throw e
                attempt++
                delay(backoff(attempt))
                continue
            }
            if (authed && resp.code == 401 && attempt < MAX_RETRIES) {
                resp.close(); auth.forceRefresh(token); attempt++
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

    /** Suspends until the response arrives; cancelling the coroutine cancels the HTTP call. */
    private suspend fun Call.await(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                cont.resume(response)
            }
        })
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
        private val length: Long,
        private val progress: (Long) -> Unit
    ) : RequestBody() {
        override fun contentType() = OCTET
        override fun contentLength() = length
        override fun writeTo(sink: BufferedSink) {
            val ins = resolver.openInputStream(uri) ?: throw IOException("Cannot open file")
            progress(-1L)   // new attempt: reset what the previous attempt reported
            ins.use { input ->
                val buf = ByteArray(128 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    sink.write(buf, 0, n)
                    progress(n.toLong())
                }
            }
        }
    }
}
