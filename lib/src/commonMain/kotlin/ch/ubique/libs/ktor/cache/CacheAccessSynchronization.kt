package ch.ubique.libs.ktor.cache

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal class CacheAccessSynchronization {
	internal class Entry() {
		val cacheEntryMutex = Mutex()
		val singleFlightMutex = Mutex()

		// only accessed with entriesMutex held
		var usage: Int = 0
	}

	internal val entriesMutex = Mutex()
	internal val entries: MutableMap<String, Entry> = HashMap()

	internal suspend inline fun <R> withCacheEntryLock(tag: String, block: () -> R): R {
		return withLockInternal(tag, block) { cacheEntryMutex }
	}

	internal suspend inline fun <R> withSingleFlight(tag: String, block: () -> R): R {
		return withLockInternal(tag, block) { singleFlightMutex }
	}

	internal suspend inline fun <R> withLockInternal(tag: String, block: () -> R, getMutex: Entry.() -> Mutex): R {
		val entry = entriesMutex.withLock {
			entries.getOrPut(tag) { Entry() }.also {
				it.usage++
			}
		}
		try {
			return entry.getMutex().withLock {
				block()
			}
		} finally {
			withContext(NonCancellable) {
				entriesMutex.withLock {
					entry.usage--
					if (entry.usage == 0) {
						entries.remove(tag)
					}
				}
			}
		}

	}
}
