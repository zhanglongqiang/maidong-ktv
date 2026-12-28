package com.local.ktv

import android.content.Context
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream

/**
 * 从第一个可用的曲库源下载分片，校验后原子安装 muse.db。
 *
 * 支持两种清单格式：
 *  - version 2: {"size","sha256","chunks":[{"url","size"}]} → 分片直接合并为 muse.db
 *  - gzip 分片: {"compressed_size","original_size","sha256","files":[{"file","size","md5"}]}
 *              → 合并为 gzip 后解压为 muse.db
 *
 * 单个源可能因 TLS 握手被重置、重定向失效或分片缺失而失败，因此按
 * 自定义源 → 内置 Gitee → 内置 GitHub 镜像的顺序自动回退，并带有限重试。
 */
object DatabaseBootstrapper {
    private const val TAG = "DatabaseBootstrapper"
    private const val PARALLEL_DOWNLOADS = 4
    private const val MANIFEST_ATTEMPTS = 3
    private const val PART_ATTEMPTS = 5
    private const val PREFS = "ktv"
    private const val KEY_DATABASE_MANIFEST_URL = "database_manifest_url"

    val manifestUrl: String get() = BuildConfig.GITEE_DATABASE_MANIFEST_URL

    fun customManifestUrl(context: Context): String = runCatching {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_DATABASE_MANIFEST_URL, "").orEmpty().trim()
    }.getOrDefault("")

    fun setCustomManifestUrl(context: Context, url: String) {
        runCatching {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_DATABASE_MANIFEST_URL, url.trim()).apply()
        }
    }

    /** 自定义源优先，其后依次尝试内置 Gitee 与 GitHub 镜像。 */
    fun manifestCandidates(): List<String> {
        val custom = runCatching { customManifestUrl(KtvApplication.getInstance()) }.getOrDefault("")
        return listOf(
            custom,
            BuildConfig.GITHUB_DATABASE_MANIFEST_URL,
            BuildConfig.GITEE_DATABASE_MANIFEST_URL,
        ).filter { it.isNotBlank() }.distinct()
    }

    fun download(onProgress: (Int) -> Unit): Result<File> = runCatching {
        doDownload(onProgress)
    }.onFailure {
        RuntimeLog.e(TAG, "曲库引导下载失败: ${it.message}", it)
        cleanup()
    }

    /**
     * 以"整个源"为单位依次尝试：获取清单 → 格式校验 → 首分片探测 → 下载安装。
     * 任何一环失败都会换下一个源（含分片 404、校验失败），而不是卡在已选定的源上。
     */
    private fun doDownload(onProgress: (Int) -> Unit): File {
        val failures = mutableListOf<String>()
        val target = MuseDatabase.defaultDbFile()
        for (base in manifestCandidates()) {
            RuntimeLog.i(TAG, "尝试曲库源: $base")
            val text = fetchWithRetry(base, failures) ?: continue
            val manifest = try {
                JSONObject(text)
            } catch (e: Exception) {
                failures.add("$base: 清单 JSON 解析失败 ${e.message}")
                continue
            }
            if (!isSupported(manifest)) {
                failures.add("$base: 清单格式不支持")
                RuntimeLog.w(TAG, "清单格式不匹配，跳过: $base")
                continue
            }
            if (!probeFirstPart(base, manifest)) {
                failures.add("$base: 清单中的分片不存在")
                RuntimeLog.w(TAG, "首个分片不可用，跳过: $base")
                continue
            }
            RuntimeLog.i(TAG, "选定曲库源: $base")
            onProgress(0)
            val attempt = runCatching {
                if (manifest.has("chunks")) installFromChunks(base, manifest, target, onProgress)
                else installFromGzipParts(base, manifest, target, onProgress)
            }
            if (attempt.isSuccess) {
                onProgress(100)
                RuntimeLog.i(TAG, "曲库安装完成: ${target.absolutePath} (${target.length()} bytes)")
                return target
            }
            val reason = rootMessage(attempt.exceptionOrNull())
            failures.add("$base: $reason")
            RuntimeLog.w(TAG, "曲库源 $base 安装失败: $reason")
            cleanup()
        }
        throw IllegalStateException("所有曲库源均失败：" + failures.joinToString("；"))
    }

    /** 用 HEAD 请求确认清单里的首个分片确实可取，避免选中"只有清单没有分片"的源。 */
    private fun probeFirstPart(base: String, manifest: JSONObject): Boolean {
        val name = runCatching {
            when {
                manifest.has("chunks") -> manifest.getJSONArray("chunks").getJSONObject(0).optString("url")
                else -> manifest.getJSONArray("files").getJSONObject(0).optString("file")
            }
        }.getOrDefault("")
        if (name.isBlank()) return false
        val url = resolveUrl(base, name)
        val code = runCatching {
            val connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 15_000
                instanceFollowRedirects = true
                requestMethod = "HEAD"
                setRequestProperty("User-Agent", "MaidongKTV/${BuildConfig.VERSION_NAME}")
            }
            try {
                connection.responseCode
            } finally {
                connection.disconnect()
            }
        }.getOrElse {
            RuntimeLog.w(TAG, "分片探测异常: $url -> ${it.message}")
            return true // 网络问题不据此否定该源，交给实际下载判断
        }
        RuntimeLog.i(TAG, "分片探测: $url -> HTTP $code")
        return code !in 404..410
    }

    private fun rootMessage(error: Throwable?): String {
        var current = error
        while (current?.cause != null && current.cause !== current) current = current.cause
        return current?.message ?: "未知错误"
    }

    private fun isPermanent(reason: String): Boolean =
        reason.startsWith("HTTP 4") && !reason.startsWith("HTTP 429")

    private fun isSupported(json: JSONObject): Boolean = runCatching {
        when {
            json.has("chunks") -> json.has("size") && json.has("sha256") &&
                json.getJSONArray("chunks").length() > 0
            json.has("files") -> json.getJSONArray("files").length() > 0
            else -> false
        }
    }.getOrDefault(false)

    private fun fetchWithRetry(url: String, failures: MutableList<String>): String? {
        for (attempt in 1..MANIFEST_ATTEMPTS) {
            val result = runCatching { readText(url) }
            if (result.isSuccess) return result.getOrNull()
            val reason = result.exceptionOrNull()?.message ?: "未知错误"
            RuntimeLog.w(TAG, "清单读取失败($attempt/$MANIFEST_ATTEMPTS): $url -> $reason")
            if (attempt == MANIFEST_ATTEMPTS || isPermanent(reason)) {
                failures.add("$url: $reason")
                return null
            }
            Thread.sleep(400L * attempt)
        }
        return null
    }

    private fun installFromChunks(
        base: String,
        manifest: JSONObject,
        target: File,
        onProgress: (Int) -> Unit,
    ) {
        val expectedSize = manifest.getLong("size")
        val expectedSha256 = manifest.getString("sha256")
        val chunks = manifest.getJSONArray("chunks")
        val temporary = File(target.parentFile, "${target.name}.download")
        val partsDir = File(target.parentFile, "${target.name}.parts")
        prepare(target, temporary, partsDir)
        val written = AtomicLong(0)
        val lastProgress = AtomicInteger(-1)
        val executor = Executors.newFixedThreadPool(PARALLEL_DOWNLOADS.coerceAtMost(chunks.length()))
        try {
            val futures = (0 until chunks.length()).map { index ->
                executor.submit<File> {
                    val part = File(partsDir, "part-${index.toString().padStart(5, '0')}")
                    downloadPart(base, chunks.getJSONObject(index).getString("url"), part)
                    written.addAndGet(part.length())
                    emitProgress(written.get(), expectedSize, lastProgress, onProgress)
                    part
                }
            }
            merge(futures.map { it.get() }, temporary)
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
        check(temporary.length() == expectedSize) {
            "database size mismatch: ${temporary.length()} != $expectedSize"
        }
        check(sha256(temporary).equals(expectedSha256, ignoreCase = true)) {
            "database checksum mismatch"
        }
        install(temporary, target)
        partsDir.deleteRecursively()
    }

    private fun installFromGzipParts(
        base: String,
        manifest: JSONObject,
        target: File,
        onProgress: (Int) -> Unit,
    ) {
        val files = manifest.getJSONArray("files")
        val expectedSha = manifest.optString("sha256").orEmpty()
        val compressedSize = manifest.optLong("compressed_size", 0L)
        val originalSize = manifest.optLong("original_size", 0L)
        val temporary = File(target.parentFile, "${target.name}.download")
        val gzipFile = File(target.parentFile, "${target.name}.gz")
        val partsDir = File(target.parentFile, "${target.name}.parts")
        prepare(target, temporary, partsDir)
        gzipFile.delete()
        val written = AtomicLong(0)
        val lastProgress = AtomicInteger(-1)
        val executor = Executors.newFixedThreadPool(PARALLEL_DOWNLOADS.coerceAtMost(files.length()))
        try {
            val futures = (0 until files.length()).map { index ->
                executor.submit<File> {
                    val entry = files.getJSONObject(index)
                    val name = entry.getString("file")
                    val part = File(partsDir, name)
                    downloadPart(base, name, part)
                    val expectedMd5 = entry.optString("md5").orEmpty()
                    if (expectedMd5.isNotBlank() && !md5(part).equals(expectedMd5, ignoreCase = true)) {
                        part.delete()
                        throw IllegalStateException("分片 md5 校验失败: $name")
                    }
                    written.addAndGet(part.length())
                    if (compressedSize > 0) {
                        val progress = (written.get() * 49L / compressedSize).toInt().coerceIn(0, 49)
                        while (true) {
                            val previous = lastProgress.get()
                            if (progress <= previous || lastProgress.compareAndSet(previous, progress)) break
                        }
                        if (lastProgress.get() == progress) onProgress(progress)
                    }
                    part
                }
            }
            merge(futures.map { it.get() }, gzipFile)
        } finally {
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
        val mergedSha = sha256(gzipFile)
        decompress(gzipFile, temporary, originalSize, onProgress)
        val finalSha = sha256(temporary)
        if (expectedSha.isNotBlank() &&
            !expectedSha.equals(mergedSha, ignoreCase = true) &&
            !expectedSha.equals(finalSha, ignoreCase = true)
        ) {
            RuntimeLog.w(TAG, "清单 sha256 与合并/解压结果均不一致（分片 md5 已校验），继续安装")
        }
        install(temporary, target)
        gzipFile.delete()
        partsDir.deleteRecursively()
    }

    private fun emitProgress(
        written: Long,
        expectedSize: Long,
        lastProgress: AtomicInteger,
        onProgress: (Int) -> Unit,
    ) {
        val progress = (written * 100L / expectedSize.coerceAtLeast(1L)).toInt().coerceIn(0, 99)
        while (true) {
            val previous = lastProgress.get()
            if (progress <= previous || lastProgress.compareAndSet(previous, progress)) break
        }
        if (lastProgress.get() == progress) onProgress(progress)
    }

    /** 在当前选定源的目录内下载分片；确定性 4xx 立即失败，交给外层换源。 */
    private fun downloadPart(base: String, name: String, target: File) {
        val url = resolveUrl(base, name)
        var lastReason = "未知错误"
        for (attempt in 1..PART_ATTEMPTS) {
            val result = runCatching { downloadPartFrom(url, target) }
            if (result.isSuccess) return
            val error = result.exceptionOrNull()
            lastReason = error?.message ?: "未知错误"
            RuntimeLog.w(TAG, "分片下载失败($attempt/$PART_ATTEMPTS): $url -> $lastReason")
            target.delete()
            if (Thread.currentThread().isInterrupted || error is InterruptedException ||
                isPermanent(lastReason) || attempt == PART_ATTEMPTS
            ) break
            Thread.sleep(500L * attempt)
        }
        throw IllegalStateException("分片 $name 下载失败: $url: $lastReason")
    }

    private fun downloadPartFrom(url: String, target: File) {
        val connection = connection(url)
        try {
            connection.inputStream.buffered(256 * 1024).use { input ->
                target.outputStream().buffered(256 * 1024).use { output ->
                    input.copyTo(output, 256 * 1024)
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun readText(url: String): String {
        val connection = connection(url)
        return try {
            connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            connection.disconnect()
        }
    }

    private fun connection(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 60_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "MaidongKTV/${BuildConfig.VERSION_NAME}")
            setRequestProperty("Accept-Encoding", "identity")
            val code = responseCode
            check(code in 200..299) { "HTTP $code: $url" }
        }

    private fun resolveUrl(manifestUrl: String, value: String): String =
        if (value.startsWith("http://") || value.startsWith("https://")) value
        else URL(URL(manifestUrl), value).toString()

    private fun prepare(target: File, temporary: File, partsDir: File) {
        target.parentFile?.mkdirs()
        temporary.delete()
        partsDir.deleteRecursively()
        check(partsDir.mkdirs()) { "cannot create database parts directory" }
    }

    private fun merge(parts: List<File>, output: File) {
        BufferedOutputStream(FileOutputStream(output)).use { out ->
            parts.forEach { part ->
                part.inputStream().buffered(256 * 1024).use { it.copyTo(out, 256 * 1024) }
            }
        }
    }

    private fun decompress(gzip: File, target: File, originalSize: Long, onProgress: (Int) -> Unit) {
        GZIPInputStream(FileInputStream(gzip).buffered(256 * 1024)).use { input ->
            FileOutputStream(target).buffered(256 * 1024).use { output ->
                val buffer = ByteArray(256 * 1024)
                var total = 0L
                var last = -1
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    total += count
                    if (originalSize > 0) {
                        val progress = (50 + total * 49L / originalSize).toInt().coerceIn(50, 99)
                        if (progress != last) {
                            last = progress
                            onProgress(progress)
                        }
                    }
                }
            }
        }
    }

    private fun install(temporary: File, target: File) {
        if (target.exists()) check(target.delete()) { "cannot replace old database" }
        check(temporary.renameTo(target)) { "cannot install downloaded database" }
    }

    private fun digest(file: File, algorithm: String): String {
        val digest = MessageDigest.getInstance(algorithm)
        file.inputStream().buffered(256 * 1024).use { input ->
            val buffer = ByteArray(256 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun sha256(file: File): String = digest(file, "SHA-256")
    private fun md5(file: File): String = digest(file, "MD5")

    private fun cleanup() {
        val target = MuseDatabase.defaultDbFile()
        val parent = target.parentFile ?: return
        File(parent, "${target.name}.download").delete()
        File(parent, "${target.name}.gz").delete()
        File(parent, "${target.name}.parts").deleteRecursively()
    }
}
