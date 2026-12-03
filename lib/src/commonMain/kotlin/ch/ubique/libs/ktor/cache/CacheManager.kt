package ch.ubique.libs.ktor.cache

import ch.ubique.libs.ktor.cache.db.NetworkCacheDatabase
import ch.ubique.libs.ktor.cache.db.executeUntilFalse
import ch.ubique.libs.ktor.cache.extensions.backoff
import ch.ubique.libs.ktor.cache.extensions.expiresDate
import ch.ubique.libs.ktor.cache.extensions.nextRefreshDate
import ch.ubique.libs.ktor.common.*
import ch.ubique.libs.ktor.http.StatusLine
import ch.ubique.libs.ktor.http.toHttpDate
import ch.ubique.libs.ktor.http.toHttpRequest
import ch.ubique.libs.ktor.http.toHttpRequestData
import io.ktor.client.HttpClient
import io.ktor.client.call.HttpClientCall
import io.ktor.client.plugins.cache.InvalidCacheStateException
import io.ktor.client.request.HttpRequestData
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.request
import io.ktor.http.*
import io.ktor.util.date.GMTDate
import io.ktor.util.filter
import io.ktor.util.flattenEntries
import io.ktor.util.sha1
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.InternalAPI
import io.ktor.utils.io.core.toByteArray
import kotlinx.atomicfu.AtomicLong
import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.updateAndGet
import kotlinx.coroutines.*
import kotlinx.io.files.Path
import kotlin.coroutines.CoroutineContext
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * Cache manager bridging Ktor requests and responses with the cached data (file cache and metadata database).
 */
internal class CacheManager(
	private val cacheDirectory: Path,
	private val cacheMetadataDatabase: NetworkCacheDatabase,
	private val cacheMaxSize: Long = CACHE_SIZE_AUTO,
) {

	private val database = cacheMetadataDatabase.networkCacheDatabaseQueries

	private val tagLock = CacheAccessSynchronization()

	private val lastCleanupRun: AtomicLong = atomic(0L)

	/**
	 * Obtain a cache handle for a request, which can be used to store and retrieve cached data.
	 */
	fun obtainCacheHandle(request: HttpRequestData): CacheHandle {
		val cacheTag = computeCacheTag(request)
		return CacheHandle(
			cacheTag,
			request.url.toString(),
			headCacheFile(cacheTag),
			bodyCacheFile(cacheTag),
			cacheMetadataDatabase,
		)
	}

	private fun headCacheFile(cacheTag: String): Path {
		return Path(cacheDirectory, "$cacheTag.head")
	}

	private fun bodyCacheFile(cacheTag: String): Path {
		return Path(cacheDirectory, "$cacheTag.body")
	}


	/** Ensure that only one request for a specific cache tag is active at one time */
	suspend inline fun <R> withSingleFlight(handle: CacheHandle, block: () -> R): R =
		tagLock.withSingleFlight(handle.cacheTag, block)

	/**
	 * Protect access to the cache entry and the associated files.
	 *
	 * Lock order: when using both withSingleFlight and withCacheEntry, acquire single flight lock first.
	 */
	suspend inline fun <R> withCacheEntryLock(handle: CacheHandle, block: () -> R): R =
		tagLock.withCacheEntryLock(handle.cacheTag, block)

	/**
	 * Store the response if it qualifies for caching. Returns a response instance that can be used further.
	 */
	internal suspend fun storeCacheableResponse(handle: CacheHandle, response: HttpResponse, injectHeader: Headers? = null): HttpResponse? {
		val cacheMetadata = response.getCacheMetadata()

		if (now() < cacheMetadata.expires || cacheMetadata.etag != null || cacheMetadata.lastModified != null) {
			val head = formattedHead(StatusLine.get(response), response.headers)
			val bodyStream = response.bodyAsChannel()

			cacheDirectory.ensureDirectory()
			handle.storeCachedData(head, bodyStream, cacheMetadata)

			return readCachedResponse(handle, response.call.client, response.request.toHttpRequestData(), injectHeader)
		} else {
			return null
		}
	}

	internal fun formattedHead(statusLine: StatusLine, headers: Headers): String {
		return statusLine.toString() + "\r\n" + headers.flattenEntries()
			.joinToString(separator = "\r\n") { it.first + ": " + it.second }
	}

	internal fun parseFormattedHead(head: List<String>, injectHeader: Headers? = null): Pair<StatusLine, Headers> {
		// status line
		val statusLine = StatusLine.parse(head.first())

		// headers
		val headers = Headers.build {
			for (headerLine in head.drop(1)) {
				val (name, value) = headerLine.split(':', limit = 2)
				append(name.trim(), value.trim())
			}
			injectHeader?.let {
				appendAll(it)
			}
		}
		return Pair(statusLine, headers)
	}

	internal fun updateCacheHeaders(handle: CacheHandle, response: HttpResponse) {
		handle.updateCacheMetadata(response.getCacheMetadata()) { oldHead: List<String> ->
			val (oldStatusLine, oldHeaders) = parseFormattedHead(oldHead)
			formattedHead(oldStatusLine, Headers.build {
				appendAll(response.headers.filter { key, value -> !headersExcludedForUpdate.contains(key) })
				appendAll(oldHeaders.filter { key, value -> headersExcludedForUpdate.contains(key) })
			})
		}
	}

	internal val headersExcludedForUpdate = listOf(
		HttpHeaders.ContentLength,
		HttpHeaders.ContentEncoding,
		HttpHeaders.ContentType,
	)

	private fun HttpResponse.getCacheMetadata(): CacheMetadata {
		val now = now()
		val backoffDate = backoff()?.plus(now)
		val expires = (expiresDate(now) ?: 0L).coerceAtLeast(backoffDate).coerceAtLeast(now)
		val nextRefresh = (nextRefreshDate() ?: expires).coerceAtLeast(backoffDate)
		val etag = headers[HttpHeaders.ETag]
		val lastModified = headers[HttpHeaders.LastModified]?.let { it.toHttpDate()?.timestamp }
		return CacheMetadata(now, nextRefresh, expires, etag, lastModified)
	}

	fun getCachedResponse(handle: CacheHandle, client: HttpClient, request: HttpRequestData, injectHeader: Headers? = null): HttpResponse {
		handle.updateLastAccessed()
		return readCachedResponse(handle, client, request, injectHeader) ?: throw InvalidCacheStateException(request.url)
	}

	private fun readCachedResponse(handle: CacheHandle, client: HttpClient, request: HttpRequestData, injectHeader: Headers? = null): HttpResponse? {
		val (head, body) = handle.getCachedData() ?: return null

		val (statusLine, headers) = parseFormattedHead(head, injectHeader)

		val nowDate = GMTDate(now())
		val response = object : HttpResponse() {
			@InternalAPI
			override val rawContent: ByteReadChannel get() = error("This is a fake response")
			override val call: HttpClientCall get() = error("This is a fake response")
			override val status: HttpStatusCode = statusLine.code
			override val version: HttpProtocolVersion = statusLine.protocol
			override val requestTime: GMTDate = nowDate
			override val responseTime: GMTDate = nowDate
			override val headers: Headers = headers
			override val coroutineContext: CoroutineContext = request.executionContext
		}
		return CachedHttpCall(client, request.toHttpRequest(), response, body).response
	}

	private fun computeCacheTag(request: HttpRequestData): String {
		val rawRequest = buildString(512) {
			append(request.method)
			append(' ')
			append(request.url.toString())
			append('\n')

			request.headers.flattenEntries()
				.map { header -> header.first.lowercase() to header.second }
				.filter { header ->
					header.first == "accept" || header.first.startsWith("accept-") || header.first == "authorization"
				}
				.forEach { header ->
					append(header.first)
					append(':')
					append(header.second)
					append('\n')
				}
		}
		@OptIn(ExperimentalEncodingApi::class)
		val cacheTag = Base64.UrlSafe.encode(sha1(rawRequest.toByteArray())).dropLast(1)
		return cacheTag
	}

	/**
	 * Remove expired cache files, and if the cache size is over the limit remove files by LRU.
	 * This will be executed async in a global scope.
	 */
	fun asyncLazyCleanup() {
		val now = now()
		if (lastCleanupRun.updateAndGet { if (it < now - CACHE_CLEANUP_INTERVAL) now else it } != now) {
			// no need for cleanup yet
			return
		}

		@OptIn(DelicateCoroutinesApi::class)
		GlobalScope.launch(Dispatchers.IO) {
			try {
				database
					.getExpired(now, now - LAST_ACCESS_IMMUNITY_TIMESPAN).executeAsList()
					.forEach { cacheTag ->
						removeCachedResource(cacheTag)
					}
				trimCacheLRU()
			} catch (e: Exception) {
				e.printStackTrace()
			} finally {
				cacheCleanupListeners.apply {
					forEach { it(this@CacheManager) }
					clear()
				}
			}
		}
	}

	/**
	 * Check if cache is above its size limit, and if so, remove files that haven't been accessed for quite some time (LRU).
	 */
	private suspend fun trimCacheLRU() {
		val maxCacheSize = maxCacheSize()
		var usedCacheSize = usedCacheSize()
		if (usedCacheSize > maxCacheSize) {
			val shredder = mutableListOf<String>()
			database
				.scanLeastRecentlyUsed(now() - LAST_ACCESS_IMMUNITY_TIMESPAN)
				.executeUntilFalse { (cacheTag, size) ->
					shredder += cacheTag
					usedCacheSize -= size
					return@executeUntilFalse usedCacheSize > maxCacheSize
				}
			shredder.forEach { cacheTag ->
				removeCachedResource(cacheTag)
			}
		}
	}

	/**
	 * Remove the cached file and its data in the cache database.
	 */
	private suspend fun removeCachedResource(cacheTag: String) {
		tagLock.withCacheEntryLock(cacheTag) {
			// delete database record
			database.remove(cacheTag)
			// delete files
			headCacheFile(cacheTag).delete()
			bodyCacheFile(cacheTag).delete()
		}
	}

	suspend fun clearCache() = withContext(Dispatchers.IO) {
		database.allTags().executeAsList().forEach { cacheTag ->
			removeCachedResource(cacheTag)
		}
		database.vacuum()
	}

	suspend fun clearCache(url: String, isPrefix: Boolean) = withContext(Dispatchers.IO) {
		run {
			if (isPrefix) {
				val escapedUrl = url.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
				database.byUrlPrefix("$escapedUrl%")
			} else {
				database.byUrl(url)
			}
		}.executeAsList().forEach { cacheTag ->
			removeCachedResource(cacheTag)
		}
	}

	fun maxCacheSize(): Long {
		if (cacheMaxSize == CACHE_SIZE_AUTO) {
			val availableSpace: Long = cacheDirectory.freeSpace() + usedCacheSize()
			return (availableSpace / 2).coerceAtMost(CACHE_SIZE_AUTO_LIMIT)
		} else {
			return cacheMaxSize
		}
	}

	fun usedCacheSize(): Long {
		return database.getUsedCacheSize().executeAsOne().sumOfSize ?: 0L
	}

	companion object {
		internal const val CACHE_SIZE_AUTO = -1L
		internal const val CACHE_SIZE_AUTO_LIMIT = 256 * 1024 * 1024L

		internal const val CACHE_CLEANUP_INTERVAL = 30 * 1000L

		/** Do not cleanup an expired cache file if it was accessed no longer than this timespan ago (in milliseconds). */
		internal const val LAST_ACCESS_IMMUNITY_TIMESPAN = 10 * 1000L

		/** Listeners that will be called after each cache cleanup operation. For testing purposes only. */
		internal val cacheCleanupListeners = mutableListOf<(CacheManager) -> Unit>()
	}

}
