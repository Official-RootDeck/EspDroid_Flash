package com.rootdeck.espdroid.espdroidflash.data

import android.content.Context
import com.esp.flash.chips.ChipRegistry
import com.rootdeck.espdroid.espdroidflash.BuildConfig
import com.rootdeck.espdroid.espdroidflash.domain.BoardProfile
import com.rootdeck.espdroid.espdroidflash.domain.CatalogSourceKind
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

class BoardCatalogRepository(
    private val context: Context,
    private val catalogUrl: String = BuildConfig.BOARD_CATALOG_URL,
    private val httpClient: OkHttpClient = defaultSafeHttpClient(),
    private val cacheDir: File = File(context.filesDir, "board_catalog_cache"),
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {

    sealed interface CatalogLoadResult {
        val profiles: List<BoardProfile>
        val sourceKind: CatalogSourceKind
        val sourceUrl: String
        val fetchedAtEpochMs: Long?
        val nonFatalError: String?

        data class Success(
            override val profiles: List<BoardProfile>,
            override val sourceKind: CatalogSourceKind,
            override val sourceUrl: String,
            override val fetchedAtEpochMs: Long?,
            override val nonFatalError: String? = null
        ) : CatalogLoadResult

        data class Failure(
            val errorMessage: String,
            val sourceUrl: String
        )
    }

    private data class CacheMeta(
        val etag: String?,
        val lastModified: String?,
        val fetchedAtEpochMs: Long,
        val sourceUrl: String
    )

    private val cachedJsonFile: File
        get() = File(cacheDir, CACHE_JSON_FILE_NAME)

    private val cachedMetaFile: File
        get() = File(cacheDir, CACHE_META_FILE_NAME)

    /**
     * Exact 30-day catalog policy:
     * - When [!forceRefresh], check valid cached JSON + metadata first.
     * - If metadata timestamp is sane (0 < fetchedAt <= nowMs) and age < 30 days, return CACHED_FRESH
     *   immediately without performing any network request.
     * - If missing, corrupt, expired (>= 30 days), future/skewed, or [forceRefresh] is true,
     *   attempt remote fetch; on failure retain and use last valid cache if present, else bundled fallback.
     */
    suspend fun loadCatalogAsync(forceRefresh: Boolean = false): Result<CatalogLoadResult.Success> =
        withContext(Dispatchers.IO) {
            cleanupTempFilesOnly()

            if (!forceRefresh) {
                val cached = readValidCachedCatalog()
                val meta = cached?.meta
                val nowMs = clockMs()
                if (cached != null && isCacheFresh(meta, catalogUrl, nowMs)) {
                    return@withContext Result.success(
                        CatalogLoadResult.Success(
                            profiles = cached.profiles,
                            sourceKind = CatalogSourceKind.CACHED_FRESH,
                            sourceUrl = meta?.sourceUrl ?: catalogUrl,
                            fetchedAtEpochMs = meta?.fetchedAtEpochMs,
                            nonFatalError = summarizeWarnings(cached.skippedWarnings)
                        )
                    )
                }
            }

        val job = currentCoroutineContext()[Job]
        val remoteOutcome = fetchRemoteCatalog(job)
        if (remoteOutcome.isSuccess) {
            cleanupObsoleteCacheArtifacts()
            return@withContext remoteOutcome
        }

        val remoteError = remoteOutcome.exceptionOrNull()?.message
            ?: "Unable to download remote board catalog."

        val cached = readValidCachedCatalog()
        if (cached != null) {
            return@withContext Result.success(
                CatalogLoadResult.Success(
                    profiles = cached.profiles,
                    sourceKind = CatalogSourceKind.CACHE_FALLBACK,
                    sourceUrl = cached.meta?.sourceUrl ?: catalogUrl,
                    fetchedAtEpochMs = cached.meta?.fetchedAtEpochMs,
                    nonFatalError = combineWarnings(remoteError, cached.skippedWarnings)
                )
            )
        }

        val bundled = readBundledAssetCatalog()
        if (bundled.isSuccess) {
            val parsed = bundled.getOrThrow()
            return@withContext Result.success(
                CatalogLoadResult.Success(
                    profiles = parsed.profiles,
                    sourceKind = CatalogSourceKind.BUNDLED_FALLBACK,
                    sourceUrl = BUNDLED_ASSET_PATH,
                    fetchedAtEpochMs = null,
                    nonFatalError = combineWarnings(remoteError, parsed.skippedWarnings)
                )
            )
        }

        Result.failure(
            IllegalStateException(
                "Remote catalog failed ($remoteError) and bundled catalog asset could not be loaded: " +
                    (bundled.exceptionOrNull()?.message ?: "unknown error")
            )
        )
    }

    suspend fun loadBundledFallbackOnly(): Result<CatalogLoadResult.Success> = withContext(Dispatchers.IO) {
        readBundledAssetCatalog().map { parsed ->
            CatalogLoadResult.Success(
                profiles = parsed.profiles,
                sourceKind = CatalogSourceKind.BUNDLED_FALLBACK,
                sourceUrl = BUNDLED_ASSET_PATH,
                fetchedAtEpochMs = null,
                nonFatalError = summarizeWarnings(parsed.skippedWarnings)
            )
        }
    }

    private fun fetchRemoteCatalog(parentJob: Job? = null): Result<CatalogLoadResult.Success> {
        return try {
            validateSafeHttpsUrl(catalogUrl)
            val validCached = readValidCachedCatalog()
            val meta = validCached?.meta
            val reqBuilder = Request.Builder()
                .url(catalogUrl)
                .header("Accept", "application/json")
                .get()

            if (validCached != null && meta != null && meta.sourceUrl == catalogUrl) {
                meta.etag?.takeIf { it.isNotBlank() }?.let { reqBuilder.header("If-None-Match", it) }
                meta.lastModified?.takeIf { it.isNotBlank() }?.let { reqBuilder.header("If-Modified-Since", it) }
            }

            executeWithValidatedHttpsRedirects(
                httpClient = httpClient,
                initialRequest = reqBuilder.build(),
                parentJob = parentJob
            ).use { resp ->
                if (resp.isRedirect) {
                    throw IOException("Exceeded maximum HTTPS redirects (${MAX_REDIRECTS}) while fetching catalog.")
                }

                if (resp.code == 304) {
                    val cached = readValidCachedCatalog()
                        ?: throw IOException("Server returned HTTP 304 Not Modified, but local cache is missing or invalid.")
                    val now = clockMs()
                    writeCacheMeta(
                        CacheMeta(
                            etag = resp.header("ETag") ?: meta?.etag,
                            lastModified = resp.header("Last-Modified") ?: meta?.lastModified,
                            fetchedAtEpochMs = now,
                            sourceUrl = catalogUrl
                        )
                    )
                    return Result.success(
                        CatalogLoadResult.Success(
                            profiles = cached.profiles,
                            sourceKind = CatalogSourceKind.CACHE_NOT_MODIFIED,
                            sourceUrl = catalogUrl,
                            fetchedAtEpochMs = now,
                            nonFatalError = summarizeWarnings(cached.skippedWarnings)
                        )
                    )
                }

                if (!resp.isSuccessful) {
                    throw IOException("HTTP ${resp.code} ${resp.message} fetching board catalog.")
                }

                validateJsonContentType(resp.header("Content-Type"))

                val body = resp.body ?: throw IOException("Empty response body from board catalog endpoint.")
                val source = body.source()
                source.request(MAX_CATALOG_BYTES + 1L)
                if (source.buffer.size > MAX_CATALOG_BYTES) {
                    throw IOException("Board catalog response exceeded ${MAX_CATALOG_BYTES / 1024} KB safety cap.")
                }
                val raw = body.string()
                val parsed = parseAndValidateCatalogWithWarnings(raw)
                val now = clockMs()

                // Write cache atomically only after full schema & policy validation passed.
                writeAtomicText(cachedJsonFile, raw)
                writeCacheMeta(
                    CacheMeta(
                        etag = resp.header("ETag"),
                        lastModified = resp.header("Last-Modified"),
                        fetchedAtEpochMs = now,
                        sourceUrl = catalogUrl
                    )
                )

                Result.success(
                    CatalogLoadResult.Success(
                        profiles = parsed.profiles,
                        sourceKind = CatalogSourceKind.REMOTE,
                        sourceUrl = catalogUrl,
                        fetchedAtEpochMs = now,
                        nonFatalError = summarizeWarnings(parsed.skippedWarnings)
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private data class CachedCatalog(
        val profiles: List<BoardProfile>,
        val skippedWarnings: List<String>,
        val meta: CacheMeta?
    )

    private fun readValidCachedCatalog(): CachedCatalog? {
        if (!cachedJsonFile.exists()) return null
        return try {
            val raw = cachedJsonFile.readText(Charsets.UTF_8)
            val parsed = parseAndValidateCatalogWithWarnings(raw)
            CachedCatalog(parsed.profiles, parsed.skippedWarnings, readCacheMeta())
        } catch (_: Exception) {
            null
        }
    }

    private fun readBundledAssetCatalog(): Result<ParsedCatalog> {
        return try {
            val raw = context.assets.open(BUNDLED_ASSET_PATH).bufferedReader(Charsets.UTF_8).use { it.readText() }
            Result.success(parseAndValidateCatalogWithWarnings(raw))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun readCacheMeta(): CacheMeta? {
        if (!cachedMetaFile.exists()) return null
        return try {
            val obj = JSONObject(cachedMetaFile.readText(Charsets.UTF_8))
            val fetched = obj.optLong("fetchedAtEpochMs", 0L)
            val sourceUrl = obj.optString("sourceUrl", "")
            if (fetched <= 0L || sourceUrl.isBlank()) {
                return null
            }
            CacheMeta(
                etag = obj.optString("etag").takeIf { it.isNotBlank() },
                lastModified = obj.optString("lastModified").takeIf { it.isNotBlank() },
                fetchedAtEpochMs = fetched,
                sourceUrl = sourceUrl
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun writeCacheMeta(meta: CacheMeta) {
        val obj = JSONObject().apply {
            put("etag", meta.etag ?: "")
            put("lastModified", meta.lastModified ?: "")
            put("fetchedAtEpochMs", meta.fetchedAtEpochMs)
            put("sourceUrl", meta.sourceUrl)
        }
        writeAtomicText(cachedMetaFile, obj.toString())
    }

    /**
     * Atomic file swap: writes to a unique temp file, flushes OS buffers via FileDescriptor.sync(),
     * and atomically replaces [target] without ever opening [target] for in-place overwrite.
     */
    private fun writeAtomicText(target: File, content: String) {
        cacheDir.mkdirs()
        if (!TempFileManager.isInsideDirectory(target, cacheDir)) {
            throw SecurityException("Catalog cache target escaped cache directory.")
        }
        val tmp = File(cacheDir, "${target.name}.${UUID.randomUUID()}.tmp")
        if (!TempFileManager.isInsideDirectory(tmp, cacheDir)) {
            throw SecurityException("Catalog temp file escaped cache directory.")
        }
        var moved = false
        try {
            FileOutputStream(tmp).use { fos ->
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

    private fun cleanupTempFilesOnly() {
        cacheDir.listFiles()?.forEach { file ->
            if (file.isFile && file.name.endsWith(".tmp")) {
                file.delete()
            }
        }
    }

    private fun cleanupObsoleteCacheArtifacts() {
        val activeNames = setOf(CACHE_JSON_FILE_NAME, CACHE_META_FILE_NAME)
        cacheDir.listFiles()?.forEach { file ->
            if (file.name !in activeNames) {
                if (file.isDirectory) {
                    file.deleteRecursively()
                } else {
                    file.delete()
                }
            }
        }
    }

    companion object {
        const val BUNDLED_ASSET_PATH = "catalog/espressif_boards_partitions.json"
        const val CATALOG_CACHE_TTL_MS = 30L * 24L * 60L * 60L * 1000L
        private const val CACHE_JSON_FILE_NAME = "boards_cache.json"
        private const val CACHE_META_FILE_NAME = "catalog_meta.json"
        private const val MAX_CATALOG_BYTES = 2L * 1024L * 1024L
        private const val MAX_FLASH_SIZE_MB = 256
        const val MAX_REDIRECTS = 3

        val ALLOWED_HOSTS = setOf(
            "raw.githubusercontent.com",
            "github.com",
            "objects.githubusercontent.com",
            "release-assets.githubusercontent.com"
        )

        private fun isCacheFresh(meta: CacheMeta?, expectedUrl: String, nowMs: Long): Boolean {
            if (meta == null) return false
            if (meta.sourceUrl != expectedUrl) return false
            if (meta.fetchedAtEpochMs <= 0L) return false
            if (meta.fetchedAtEpochMs > nowMs) return false
            val ageMs = nowMs - meta.fetchedAtEpochMs
            return ageMs < CATALOG_CACHE_TTL_MS
        }

        fun defaultSafeHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .build()

        fun validateRedirectHopUrl(baseUrl: okhttp3.HttpUrl, locationHeader: String?): okhttp3.HttpUrl {
            val location = locationHeader?.trim()?.takeIf { it.isNotEmpty() }
                ?: throw IOException("Blocked HTTPS redirect missing Location header.")
            val resolved = baseUrl.resolve(location)
                ?: throw IOException("Blocked malformed HTTPS redirect Location '$location'.")
            if (!resolved.isHttps) {
                throw IOException("Blocked HTTP downgrade redirect to '${resolved.host}'.")
            }
            if (resolved.username.isNotEmpty() || resolved.password.isNotEmpty()) {
                throw IOException("Blocked HTTPS redirect containing embedded credentials.")
            }
            if (resolved.host.lowercase(Locale.US) !in ALLOWED_HOSTS) {
                throw IOException("Blocked HTTPS redirect to untrusted host '${resolved.host}'.")
            }
            if (resolved.encodedPath.contains("..")) {
                throw IOException("Blocked HTTPS redirect containing path traversal.")
            }
            return resolved
        }

        fun executeWithValidatedHttpsRedirects(
            httpClient: OkHttpClient,
            initialRequest: Request,
            maxRedirects: Int = MAX_REDIRECTS,
            parentJob: Job? = null
        ): okhttp3.Response {
            var currentRequest = initialRequest
            var hops = 0
            while (true) {
                if (parentJob?.isCancelled == true) {
                    throw IOException("Request cancelled.")
                }
                val call = httpClient.newCall(currentRequest)
                val handle = parentJob?.invokeOnCompletion { err ->
                    if (err != null) {
                        call.cancel()
                    }
                }
                val resp = try {
                    call.execute()
                } finally {
                    handle?.dispose()
                }
                if (!resp.isRedirect) {
                    return resp
                }
                val code = resp.code
                val location = resp.header("Location")
                resp.close()
                if (hops >= maxRedirects) {
                    throw IOException("Blocked excessive HTTPS redirects ($hops/$maxRedirects, HTTP $code).")
                }
                val nextUrl = validateRedirectHopUrl(currentRequest.url, location)
                hops++
                val nextBuilder = Request.Builder()
                    .url(nextUrl)
                    .get()
                currentRequest.header("Accept")?.let { nextBuilder.header("Accept", it) }
                currentRequest = nextBuilder.build()
            }
        }

        fun validateJsonContentType(contentTypeHeader: String?) {
            val mime = contentTypeHeader?.substringBefore(';')?.trim()?.lowercase(Locale.US)
                ?.takeIf { it.isNotEmpty() } ?: return
            val allowed = mime == "application/json" ||
                mime.endsWith("+json") ||
                mime == "text/plain" ||
                mime == "text/json"
            if (!allowed) {
                throw IOException("Unexpected board catalog Content-Type '$mime' (expected JSON).")
            }
        }

        fun validateSafeHttpsUrl(rawUrl: String) {
            val parsed = rawUrl.trim().toHttpUrlOrNull()
                ?: throw IllegalArgumentException("Catalog URL is empty or invalid HTTPS URL.")
            if (!parsed.isHttps) {
                throw IllegalArgumentException("Catalog URL must use HTTPS.")
            }
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) {
                throw IllegalArgumentException("Catalog URL must not contain embedded credentials.")
            }
            if (parsed.host.lowercase(Locale.US) !in ALLOWED_HOSTS) {
                throw IllegalArgumentException("Catalog host '${parsed.host}' is not in the allowlisted GitHub sources.")
            }
            val encodedPath = parsed.encodedPath
            if (encodedPath.contains("..") || parsed.pathSegments.size < 3 ||
                !encodedPath.lowercase(Locale.US).endsWith(".json")
            ) {
                throw IllegalArgumentException("Catalog path '$encodedPath' violates repository JSON policy.")
            }
            if (parsed.query != null) {
                throw IllegalArgumentException("Catalog URL must not contain unexpected query parameters.")
            }
        }

        data class ParsedCatalog(
            val profiles: List<BoardProfile>,
            val skippedWarnings: List<String> = emptyList()
        )

        private fun summarizeWarnings(warnings: List<String>): String? {
            if (warnings.isEmpty()) return null
            val preview = warnings.take(2).joinToString("; ")
            val suffix = if (warnings.size > 2) " (+${warnings.size - 2} more)" else ""
            return "Skipped ${warnings.size} unsupported/invalid catalog profile(s): $preview$suffix"
        }

        private fun combineWarnings(primaryError: String, skippedWarnings: List<String>): String {
            val skipped = summarizeWarnings(skippedWarnings)
            return if (skipped == null) primaryError else "$primaryError ($skipped)"
        }

        fun parseAndValidateCatalogJson(rawJson: String): List<BoardProfile> =
            parseAndValidateCatalogWithWarnings(rawJson).profiles

        fun parseAndValidateCatalogWithWarnings(rawJson: String): ParsedCatalog {
            val trimmed = rawJson.trim()
            if (trimmed.isEmpty()) {
                throw IllegalArgumentException("Board catalog JSON is empty.")
            }
            if (trimmed.startsWith("<")) {
                throw IllegalArgumentException("Expected JSON array, received HTML/XML payload.")
            }
            val array = JSONArray(trimmed)
            if (array.length() == 0) {
                throw IllegalArgumentException("Board catalog JSON array must contain at least one board record.")
            }

            val chipRegistry = ChipRegistry.getDefault()
            val rawItems = ArrayList<BoardProfile>(array.length())
            val skippedWarnings = mutableListOf<String>()
            val boardCounts = HashMap<String, Int>()
            val seenCompositeIds = HashSet<String>()
            val seenExplicitIds = HashSet<String>()

            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i)
                if (obj == null) {
                    skippedWarnings += "Record $i is not a JSON object"
                    continue
                }

                val boardName = (obj.opt("BoardName") as? String)?.trim().orEmpty()
                val chip = (obj.opt("Chip") as? String)?.trim().orEmpty()
                if (boardName.isEmpty()) {
                    skippedWarnings += "Record $i is missing 'BoardName'"
                    continue
                }
                if (chip.isEmpty()) {
                    skippedWarnings += "'$boardName' is missing 'Chip'"
                    continue
                }
                val resolvedCap = chipRegistry.findByName(chip)
                if (resolvedCap == null) {
                    skippedWarnings += "'$boardName' references unknown chip '$chip'"
                    continue
                }
                if (!resolvedCap.isSupportedByEngine) {
                    skippedWarnings += "'$boardName' ($chip) is currently unsupported"
                    continue
                }

                if (!obj.has("FlashSizeMB") || obj.isNull("FlashSizeMB")) {
                    skippedWarnings += "'$boardName' is missing 'FlashSizeMB'"
                    continue
                }
                val flashMbRaw = obj.opt("FlashSizeMB")
                val flashMb: Int? = when (flashMbRaw) {
                    is Int -> if (flashMbRaw in 1..MAX_FLASH_SIZE_MB) flashMbRaw else null
                    is Long -> if (flashMbRaw in 1L..MAX_FLASH_SIZE_MB.toLong()) flashMbRaw.toInt() else null
                    null -> null
                    else -> null
                }
                if (flashMb == null) {
                    skippedWarnings += "'$boardName' has invalid FlashSizeMB"
                    continue
                }

                val explicitId = (obj.opt("id") as? String)?.trim().orEmpty()
                if (explicitId.isNotEmpty() && !seenExplicitIds.add(explicitId)) {
                    skippedWarnings += "Skipped duplicate explicit id '$explicitId' for '$boardName'"
                    continue
                }

                val fileLink = (obj.opt("fileLink") as? String)?.trim().orEmpty()
                val linkUrl = fileLink.toHttpUrlOrNull()
                if (linkUrl == null ||
                    !linkUrl.isHttps ||
                    linkUrl.username.isNotEmpty() ||
                    linkUrl.password.isNotEmpty() ||
                    linkUrl.host.lowercase(Locale.US) !in ALLOWED_HOSTS
                ) {
                    skippedWarnings += "'$boardName' has invalid or non-allowlisted fileLink"
                    continue
                }
                val linkPath = linkUrl.encodedPath
                if (linkPath.contains("..") || !linkPath.lowercase(Locale.US).endsWith(".csv") || linkUrl.query != null) {
                    skippedWarnings += "'$boardName' fileLink path is not a clean .csv URL"
                    continue
                }

                val compositeId = "$boardName|$chip|$flashMb|$fileLink"
                if (!seenCompositeIds.add(compositeId)) {
                    skippedWarnings += "Skipped duplicate board profile '$boardName ($chip, ${flashMb}MB)'"
                    continue
                }
                val boardId = explicitId.ifEmpty { compositeId }
                boardCounts[boardName] = (boardCounts[boardName] ?: 0) + 1
                rawItems += BoardProfile(
                    id = boardId,
                    boardName = boardName,
                    chip = chip,
                    flashSizeMb = flashMb,
                    fileLink = fileLink
                )
            }

            if (rawItems.isEmpty()) {
                throw IllegalArgumentException(
                    skippedWarnings.firstOrNull()
                        ?: "No valid supported board profiles found in catalog."
                )
            }

            val profiles = rawItems.map { item ->
                val count = boardCounts[item.boardName] ?: 1
                item.copy(hasSizeVariants = count > 1)
            }
            return ParsedCatalog(profiles = profiles, skippedWarnings = skippedWarnings)
        }
    }
}
