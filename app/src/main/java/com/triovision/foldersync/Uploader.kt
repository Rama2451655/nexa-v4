package com.triovision.foldersync

import android.content.ContentResolver
import android.net.Uri
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * One upload run. Scans the selected folders in parallel, creates every remote folder up front
 * (batched), then pushes many files at once: small files on many parallel connections, big files
 * in chunked sessions on a few more. Create a new instance for each run.
 */
class Uploader(
    private val resolver: ContentResolver,
    private val graph: GraphClient,
    private val skipExisting: Boolean
) {
    class FileItem(val uri: Uri, val size: Long, val remote: String)
    class Plan(val files: List<FileItem>, val dirs: Set<String>, val totalBytes: Long)

    companion object {
        private const val TINY_WORKERS = 16     // < 4 MB
        private const val MEDIUM_WORKERS = 6    // 4 - 60 MB, single streaming PUT
        private const val LARGE_WORKERS = 3     // > 60 MB, chunked session
    }

    // Live numbers read by the UI.
    @Volatile var stage: String = ""
    val scanned = AtomicInteger()
    val doneBytes = AtomicLong()
    val doneFiles = AtomicInteger()
    val failed = AtomicInteger()
    val skipped = AtomicInteger()
    val logs = ConcurrentLinkedQueue<String>()

    private val files = ConcurrentLinkedQueue<FileItem>()
    private val seen: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val dirs: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val remoteSizes = ConcurrentHashMap<String, Long>()
    private val scanGate = Semaphore(16)

    // ---------------- 1. scan ----------------

    suspend fun scan(sels: List<Sel>, dest: String): Plan = withContext(Dispatchers.IO) {
        stage = "Scanning folders…"
        var prefix = ""
        for (part in dest.split('/').filter { it.isNotEmpty() }) {
            prefix = joinPath(prefix, part)
            dirs.add(prefix)
        }
        coroutineScope {
            for (s in sels) {
                val remote = joinPath(dest, sanitizeName(s.name))
                if (s.tree == "file") {
                    launch { walkFile(File(s.docId), remote) }
                } else {
                    val tree = Uri.parse(s.tree)
                    launch { walk(tree, s.docId, remote) }
                }
            }
        }
        val list = files.toList()
        Plan(list, HashSet(dirs), list.sumOf { it.size })
    }

    private suspend fun walk(tree: Uri, docId: String, remoteDir: String) {
        dirs.add(remoteDir)
        val children = try {
            scanGate.withPermit { LocalFs.list(resolver, tree, docId) }
        } catch (e: java.io.IOException) {
            failed.incrementAndGet()
            logs.add("FAILED to read folder $remoteDir: ${e.message}")
            return
        }
        coroutineScope {
            for (c in children) {
                val path = joinPath(remoteDir, sanitizeName(c.name))
                if (c.isDir) {
                    launch { walk(tree, c.docId, path) }
                } else if (seen.add(path)) {
                    files.add(FileItem(LocalFs.docUri(tree, c.docId), c.size, path))
                    scanned.incrementAndGet()
                }
            }
        }
    }

    /** Internal-storage folder (picked with tick boxes): plain File access. */
    private suspend fun walkFile(dir: File, remoteDir: String) {
        dirs.add(remoteDir)
        val children = dir.listFiles()
        if (children == null) {
            failed.incrementAndGet()
            logs.add("FAILED to read folder $remoteDir: no access")
            return
        }
        coroutineScope {
            for (c in children) {
                val path = joinPath(remoteDir, sanitizeName(c.name))
                if (c.isDirectory) {
                    launch { walkFile(c, path) }
                } else if (c.isFile && seen.add(path)) {
                    files.add(FileItem(Uri.fromFile(c), c.length(), path))
                    scanned.incrementAndGet()
                }
            }
        }
    }

    // ---------------- 2. upload ----------------

    suspend fun run(plan: Plan) = coroutineScope {
        if (skipExisting) {
            stage = "Comparing with OneDrive…"
            loadRemoteSizes(plan)
        }
        stage = "Creating folders…"
        createFolders(plan.dirs)

        stage = "Uploading…"
        val tiny = plan.files.filter { it.size < GraphClient.TINY_LIMIT }
        val medium = plan.files.filter { it.size >= GraphClient.TINY_LIMIT && it.size <= GraphClient.SIMPLE_LIMIT }
            .sortedByDescending { it.size }
        val large = plan.files.filter { it.size > GraphClient.SIMPLE_LIMIT }.sortedByDescending { it.size }
        workers(tiny, TINY_WORKERS)
        workers(medium, MEDIUM_WORKERS)
        workers(large, LARGE_WORKERS)
    }

    private suspend fun loadRemoteSizes(plan: Plan) {
        val folders = plan.files.map { it.remote.substringBeforeLast('/', "") }.toSet()
        val gate = Semaphore(16)
        coroutineScope {
            for (d in folders) {
                launch {
                    val m = gate.withPermit { graph.listRemote(d) }
                    if (m != null) for ((name, size) in m) remoteSizes[joinPath(d, name)] = size
                }
            }
        }
    }

    /** Parents first (level by level), 20 folders per batch request, several batches at once. */
    private suspend fun createFolders(all: Set<String>) {
        val levels = all.groupBy { d -> d.count { it == '/' } }.toSortedMap()
        val gate = Semaphore(10)
        for ((_, level) in levels) {
            coroutineScope {
                for (chunk in level.chunked(20)) {
                    launch { gate.withPermit { graph.ensureFolders(chunk) } }
                }
            }
        }
    }

    private fun CoroutineScope.workers(list: List<FileItem>, count: Int) {
        if (list.isEmpty()) return
        val next = AtomicInteger(0)
        repeat(minOf(count, list.size)) {
            launch {
                while (true) {
                    val i = next.getAndIncrement()
                    if (i >= list.size) break
                    uploadOne(list[i])
                }
            }
        }
    }

    private suspend fun uploadOne(f: FileItem) {
        if (skipExisting && remoteSizes[f.remote] == f.size) {
            skipped.incrementAndGet()
            doneBytes.addAndGet(f.size)
            doneFiles.incrementAndGet()
            return
        }
        try {
            graph.uploadFile(resolver, f.uri, f.size, f.remote) { doneBytes.addAndGet(it) }
            doneFiles.incrementAndGet()
        } catch (e: CancellationException) {
            throw e
        } catch (e: NotSignedInException) {
            throw e
        } catch (e: Exception) {
            failed.incrementAndGet()
            logs.add("FAILED ${f.remote}: ${e.message}")
        }
    }
}
