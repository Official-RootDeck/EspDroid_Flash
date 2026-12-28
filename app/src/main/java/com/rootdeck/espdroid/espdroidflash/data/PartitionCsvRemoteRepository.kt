package com.rootdeck.espdroid.espdroidflash.data

import android.content.Context
import com.esp.flash.partition.PartitionCsvParser
import com.esp.flash.partition.PartitionTable
import com.rootdeck.espdroid.espdroidflash.domain.BoardProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Locale

class PartitionCsvRemoteRepository(
    private val context: Context,
    private val httpClient: OkHttpClient = BoardCatalogRepository.defaultSafeHttpClient(),
    private val cacheDir: File = File(context.filesDir, "partition_csv_cache")
) {

    data class PartitionCsvLoadResult(
        val fileName: String,
        val sourceUrl: String,
        val csvText: String,
        val parsedTable: PartitionTable,
        val isFromCache: Boolean,
        val isBundledFallback: Boolean = false,
        val fetchedAtEpochMs: Long,
        val warningNote: String? = null
    )

    private data class CsvCacheMeta(
        val boardId: String,
        val etag: String?,
        val lastModified: String?,
        val fetchedAtEpochMs: Long,
        val sourceUrl: String
    )

    suspend fun loadBoardPartitionCsv(
        profile: BoardProfile,
        partitionTableOffset: Long,
        forceRefresh: Boolean = false
    ): Result<PartitionCsvLoadResult> = withContext(Dispatchers.IO) {
        val url = profile.fileLink.trim()
        val derivedFileName = deriveCsvFileName(url)
        try {
            validateSafeCsvUrl(url)
        } catch (e: Exception) {
            return@withContext Result.failure(e)
        }

        // Key cache strictly per (boardId + url) so one board's CSV can never leak into another board.
        val key = sha256Hex("${profile.id}|$url")
        val csvFile = File(cacheDir, "$key.csv")
        val metaFile = File(cacheDir, "$key.meta.json")
        val existingMeta = readMeta(metaFile)
        val validExistingMeta = existingMeta?.takeIf {
            it.boardId == profile.id && it.sourceUrl == url
        }
        val parentJob = currentCoroutineContext()[Job]

        if (!forceRefresh) {
            val cached = if (validExistingMeta != null) {
                tryReadValidCachedCsv(csvFile, partitionTableOffset)
            } else {
                null
            }
            val remoteTry = fetchAndValidateRemoteCsv(
                boardId = profile.id,
                url = url,
                fileName = derivedFileName,
                partitionTableOffset = partitionTableOffset,
                csvFile = csvFile,
                metaFile = metaFile,
                meta = validExistingMeta,
                parentJob = parentJob
            )
            if (remoteTry.isSuccess) {
                return@withContext remoteTry
            }
            if (cached != null && validExistingMeta != null) {
                val remoteErr = remoteTry.exceptionOrNull()?.message ?: "Network unavailable"
                return@withContext Result.success(
                    PartitionCsvLoadResult(
                        fileName = derivedFileName,
                        sourceUrl = url,
                        csvText = cached.first,
                        parsedTable = cached.second,
                        isFromCache = true,
                        isBundledFallback = false,
                        fetchedAtEpochMs = validExistingMeta.fetchedAtEpochMs,
                        warningNote = "Using cached partition CSV ($remoteErr)"
                    )
                )
            }
            // Use bundled fallback ONLY if verified to match this board's exact CSV filename.
            val bundledFallback = tryLoadVerifiedBundledFallbackCsv(
                derivedFileName = derivedFileName,
                sourceUrl = url,
                partitionTableOffset = partitionTableOffset
            )
            if (bundledFallback != null) {
                return@withContext Result.success(bundledFallback)
            }
            return@withContext remoteTry
        }

        val forcedRemote = fetchAndValidateRemoteCsv(
            boardId = profile.id,
            url = url,
            fileName = derivedFileName,
            partitionTableOffset = partitionTableOffset,
            csvFile = csvFile,
            metaFile = metaFile,
            meta = null,
            parentJob = parentJob
        )
        if (forcedRemote.isSuccess) {
            return@withContext forcedRemote
        }
        val cachedFallback = if (validExistingMeta != null) {
            tryReadValidCachedCsv(csvFile, partitionTableOffset)?.let { cached ->
                PartitionCsvLoadResult(
                    fileName = derivedFileName,
                    sourceUrl = url,
                    csvText = cached.first,
                    parsedTable = cached.second,
                    isFromCache = true,
                    isBundledFallback = false,
                    fetchedAtEpochMs = validExistingMeta.fetchedAtEpochMs,
                    warningNote = "Using cached partition CSV (${forcedRemote.exceptionOrNull()?.message ?: "offline"})"
                )
            }
        } else {
            null
        }
        if (cachedFallback != null) {
            return@withContext Result.success(cachedFallback)
        }
        val bundledFallback = tryLoadVerifiedBundledFallbackCsv(
            derivedFileName = derivedFileName,
            sourceUrl = url,
            partitionTableOffset = partitionTableOffset
        )
        if (bundledFallback != null) {
            return@withContext Result.success(bundledFallback)
        }
        forcedRemote
    }

    private fun tryLoadVerifiedBundledFallbackCsv(
        derivedFileName: String,
        sourceUrl: String,
        partitionTableOffset: Long
    ): PartitionCsvLoadResult? {
        val assetPath = BUNDLED_FALLBACK_ASSET_BY_FILENAME[derivedFileName.lowercase(Locale.US)]
            ?: return null
        return try {
            val csvText = context.assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
            val parsedTable = PartitionCsvParser.parse(csvText, partitionTableOffset)
            PartitionCsvLoadResult(
                fileName = derivedFileName,
                sourceUrl = sourceUrl,
                csvText = csvText,
                parsedTable = parsedTable,
                isFromCache = false,
                isBundledFallback = true,
                fetchedAtEpochMs = System.currentTimeMillis(),
                warningNote = "Offline — using bundled fallback $derivedFileName"
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun fetchAndValidateRemoteCsv(
        boardId: String,
        url: String,
        fileName: String,
        partitionTableOffset: Long,
        csvFile: File,
        metaFile: File,
        meta: CsvCacheMeta?,
        parentJob: Job?
    ): Result<PartitionCsvLoadResult> {
        return try {
            val reqBuilder = Request.Builder()
                .url(url)
                .header("Accept", "text/csv, text/plain;q=0.9")
                .get()

            if (meta != null && meta.boardId == boardId && meta.sourceUrl == url && csvFile.exists()) {
                meta.etag?.takeIf { it.isNotBlank() }?.let { reqBuilder.header("If-None-Match", it) }
                meta.lastModified?.takeIf { it.isNotBlank() }?.let { reqBuilder.header("If-Modified-Since", it) }
            }

            BoardCatalogRepository.executeWithValidatedHttpsRedirects(
                httpClient = httpClient,
                initialRequest = reqBuilder.build(),
                parentJob = parentJob
            ).use { resp ->
                if (resp.isRedirect) {
                    throw IOException("Exceeded maximum HTTPS redirects loading partition CSV.")
                }
                if (resp.code == 304) {
                    if (meta == null || meta.boardId != boardId || meta.sourceUrl != url) {
                        throw IOException("Server returned HTTP 304, but per-board cached CSV metadata is missing.")
                    }
                    val cached = tryReadValidCachedCsv(csvFile, partitionTableOffset)
                        ?: throw IOException("Server returned HTTP 304, but cached CSV is invalid or missing.")
                    val now = System.currentTimeMillis()
                    writeMeta(
                        metaFile,
                        CsvCacheMeta(
                            boardId = boardId,
                            etag = resp.header("ETag") ?: meta.etag,
                            lastModified = resp.header("Last-Modified") ?: meta.lastModified,
                            fetchedAtEpochMs = now,
                            sourceUrl = url
                        )
                    )
                    return Result.success(
                        PartitionCsvLoadResult(
                            fileName = fileName,
                            sourceUrl = url,
                            csvText = cached.first,
                            parsedTable = cached.second,
                            isFromCache = true,
                            isBundledFallback = false,
                            fetchedAtEpochMs = now
                        )
                    )
                }

                if (!resp.isSuccessful) {
                    throw IOException("HTTP ${resp.code} ${resp.message} fetching $fileName.")
                }

                validateCsvContentType(resp.header("Content-Type"))

                val body = resp.body ?: throw IOException("Empty response body for $fileName.")
                val source = body.source()
                source.request(MAX_CSV_BYTES + 1L)
                if (source.buffer.size > MAX_CSV_BYTES) {
                    throw IOException("Partition CSV exceeded ${MAX_CSV_BYTES / 1024} KB safety limit.")
                }

                val csvText = body.string()
                val lowerHead = csvText.trimStart().lowercase(Locale.US)
                if (lowerHead.startsWith("<!doctype") || lowerHead.startsWith("<html") || lowerHead.startsWith("<xml")) {
                    throw IOException("Server returned HTML instead of an ESP-IDF partition CSV.")
                }

                val parsedTable = PartitionCsvParser.parse(csvText, partitionTableOffset)
                val now = System.currentTimeMillis()
                writeAtomic(csvFile, csvText)
                writeMeta(
                    metaFile,
                    CsvCacheMeta(
                        boardId = boardId,
                        etag = resp.header("ETag"),
                        lastModified = resp.header("Last-Modified"),
                        fetchedAtEpochMs = now,
                        sourceUrl = url
                    )
                )

                Result.success(
                    PartitionCsvLoadResult(
                        fileName = fileName,
                        sourceUrl = url,
                        csvText = csvText,
                        parsedTable = parsedTable,
                        isFromCache = false,
                        isBundledFallback = false,
                        fetchedAtEpochMs = now
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun validateCsvContentType(contentTypeHeader: String?) {
        val mime = contentTypeHeader?.substringBefore(';')?.trim()?.lowercase(Locale.US)
            ?.takeIf { it.isNotEmpty() } ?: return
        val allowed = mime == "text/csv" ||
            mime == "text/plain" ||
            mime == "application/csv" ||
            mime == "text/comma-separated-values"
        if (!allowed) {
            throw IOException("Unexpected partition CSV Content-Type '$mime'.")
        }
    }

    private fun tryReadValidCachedCsv(
        csvFile: File,
        partitionTableOffset: Long
    ): Pair<String, PartitionTable>? {
        if (!csvFile.exists()) return null
        return try {
            val text = csvFile.readText(Charsets.UTF_8)
            val parsed = PartitionCsvParser.parse(text, partitionTableOffset)
            text to parsed
        } catch (_: Exception) {
            null
        }
    }

    private fun readMeta(metaFile: File): CsvCacheMeta? {
        if (!metaFile.exists()) return null
        return try {
            val obj = JSONObject(metaFile.readText(Charsets.UTF_8))
            val boardId = obj.optString("boardId", "")
            val sourceUrl = obj.optString("sourceUrl", "")
            val fetchedAt = obj.optLong("fetchedAtEpochMs", 0L)
            if (boardId.isBlank() || sourceUrl.isBlank() || fetchedAt <= 0L) {
                return null
            }
            CsvCacheMeta(
                boardId = boardId,
                etag = obj.optString("etag").takeIf { it.isNotBlank() },
                lastModified = obj.optString("lastModified").takeIf { it.isNotBlank() },
                fetchedAtEpochMs = fetchedAt,
                sourceUrl = sourceUrl
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun writeMeta(metaFile: File, meta: CsvCacheMeta) {
        val obj = JSONObject().apply {
            put("boardId", meta.boardId)
            put("etag", meta.etag ?: "")
            put("lastModified", meta.lastModified ?: "")
            put("fetchedAtEpochMs", meta.fetchedAtEpochMs)
            put("sourceUrl", meta.sourceUrl)
        }
        writeAtomic(metaFile, obj.toString())
    }

    private fun writeAtomic(target: File, content: String) {
        cacheDir.mkdirs()
        if (!TempFileManager.isInsideDirectory(target, cacheDir)) {
            throw SecurityException("Partition CSV cache target escaped cache directory.")
        }
        val tmp = File(cacheDir, "${target.name}.${java.util.UUID.randomUUID()}.tmp")
        if (!TempFileManager.isInsideDirectory(tmp, cacheDir)) {
            throw SecurityException("Partition CSV temp file escaped cache directory.")
        }
        var moved = false
        try {
            java.io.FileOutputStream(tmp).use { fos ->
                fos.write(content.toByteArray(Charsets.UTF_8))
                fos.flush()
                try {
                    fos.fd.sync()
                } catch (_: IOException) {
                }
            }
            TempFileManager.atomicMoveFile(tmp, target)
            moved = true
        } finally {
            if (!moved && tmp.exists()) {
                tmp.delete()
            }
        }
    }

    companion object {
        private const val MAX_CSV_BYTES = 128L * 1024L
        private val ALLOWED_HOSTS = BoardCatalogRepository.ALLOWED_HOSTS

        private val BUNDLED_FALLBACK_ASSET_BY_FILENAME = mapOf(
            "huge_app.csv" to "partitions/partitions_huge_app.csv",
            "partitions_huge_app.csv" to "partitions/partitions_huge_app.csv",
            "partitions_singleapp.csv" to "partitions/partitions_singleapp.csv",
            "singleapp.csv" to "partitions/partitions_singleapp.csv",
            "partitions_two_ota.csv" to "partitions/partitions_two_ota.csv",
            "two_ota.csv" to "partitions/partitions_two_ota.csv"
        )

        fun deriveCsvFileName(url: String): String {
            val parsed = url.trim().toHttpUrlOrNull()
            val lastSeg = parsed?.pathSegments?.lastOrNull()?.takeIf { it.isNotBlank() }
            return lastSeg ?: "partitions.csv"
        }

        fun validateSafeCsvUrl(rawUrl: String) {
            val parsed = rawUrl.trim().toHttpUrlOrNull()
                ?: throw IllegalArgumentException("Board profile partition CSV link is missing or malformed.")
            if (!parsed.isHttps) {
                throw IllegalArgumentException("Partition CSV URL must use HTTPS.")
            }
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
                throw IllegalArgumentException("Partition CSV URL must not contain embedded credentials.")
            }
            if (parsed.host.lowercase(Locale.US) !in ALLOWED_HOSTS) {
                throw IllegalArgumentException("Partition CSV host '${parsed.host}' is not in the allowlisted Espressif/GitHub sources.")
            }
            val path = parsed.encodedPath
            if (path.contains("..") || !path.lowercase(Locale.US).endsWith(".csv") || parsed.query != null) {
                throw IllegalArgumentException("Partition CSV path '$path' is not an allowlisted .csv resource.")
            }
        }

        private fun sha256Hex(input: String): String {
            val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}
