package ch.ubique.libs.ktor.flow

import app.cash.turbine.test
import ch.ubique.libs.ktor.cache.extensions.cacheControl
import ch.ubique.libs.ktor.common.now
import ch.ubique.libs.ktor.common.skipTime
import ch.ubique.libs.ktor.header
import ch.ubique.libs.ktor.http.toHttpDateString
import ch.ubique.libs.ktor.testUbiquache
import ch.ubique.libs.ktor.withServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondOk
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.headers
import io.ktor.util.date.GMTDate
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class KtorStateFlowTest {

	@Test
	fun singleRequest() = runTest {
		withServer { number, request ->
			respond(
				content = "body",
			)
		}.testUbiquache { client ->
			val stateFlow = ktorStateFlow<String> { cacheControl ->
				client.get("http://test/") {
					cacheControl(cacheControl)
				}
			}

			stateFlow.test {
				val loading = awaitItem()
				assertIs<RequestState.Loading>(loading)

				val result = awaitItem()
				assertIs<RequestState.Result<String>>(result)
				assertEquals("body", result.data)
			}

			assertEquals(1, responseHistory.size)
		}
	}

	@Test
	fun ubiquacheNotApplied() = runTest {
		val mockEngine = MockEngine { request ->
			respond(
				content = "body",
			)
		}

		val client = HttpClient(mockEngine)

		val stateFlow = ktorStateFlow<String> { cacheControl ->
			client.get("http://test/") {
				cacheControl(cacheControl)
			}
		}

		stateFlow.test {
			val loading = awaitItem()
			assertIs<RequestState.Loading>(loading)

			val error = awaitItem()
			assertIs<RequestState.Error>(error)
			assertIs<IllegalStateException>(error.exception)
		}

		assertEquals(1, mockEngine.responseHistory.size)
	}

	@Test
	fun fromCache() = runTest {
		withServer { number, request ->
			respond(
				content = "#$number",
				headers = headers {
					header(HttpHeaders.Expires, GMTDate(now() + 9000L).toHttpDateString())
				}
			)
		}.testUbiquache { client ->
			run {
				val stateFlow = ktorStateFlow<String> { cacheControl ->
					client.get("http://test/") {
						cacheControl(cacheControl)
					}
				}
				stateFlow.test {
					val loading = awaitItem()
					assertIs<RequestState.Loading>(loading)

					val result = awaitItem()
					assertIs<RequestState.Result<String>>(result)
					assertEquals("#1", result.data)
				}
				assertEquals(1, responseHistory.size)
			}
			run {
				val stateFlow = ktorStateFlow<String> { cacheControl ->
					client.get("http://test/") {
						cacheControl(cacheControl)
					}
				}
				stateFlow.test {
					val loading = awaitItem()
					assertIs<RequestState.Loading>(loading)

					val result = awaitItem()
					assertIs<RequestState.Result<String>>(result)
					assertEquals("#1", result.data)
				}
				assertEquals(1, responseHistory.size)
			}
		}
	}

	@Test
	fun expiredCache() = runTest {
		withServer { number, request ->
			respond(
				content = "#$number",
				headers = headers {
					header(HttpHeaders.Expires, GMTDate(now() + 1000L).toHttpDateString())
				}
			)
		}.testUbiquache { client ->
			run {
				val stateFlow = ktorStateFlow<String> { cacheControl ->
					client.get("http://test/") {
						cacheControl(cacheControl)
					}
				}
				stateFlow.test {
					val loading = awaitItem()
					assertIs<RequestState.Loading>(loading)

					val result = awaitItem()
					assertIs<RequestState.Result<String>>(result)
					assertEquals("#1", result.data)
				}
				assertEquals(1, responseHistory.size)
			}
			skipTime(2000)
			run {
				val stateFlow = ktorStateFlow<String> { cacheControl ->
					client.get("http://test/") {
						cacheControl(cacheControl)
					}
				}
				stateFlow.test {
					val loading = awaitItem()
					assertIs<RequestState.Loading>(loading)

					val result = awaitItem()
					assertIs<RequestState.Result<String>>(result)
					assertEquals("#2", result.data)
				}
				assertEquals(2, responseHistory.size)
			}
		}
	}

	@Test
	fun fromCache_repeatRequestOnExpiry() = runTest {
		withServer { number, request ->
			respond(
				content = "#$number",
				headers = headers {
					header(HttpHeaders.CacheControl, "max-age=10")
				}
			)
		}.testUbiquache { client ->
			run {
				val stateFlow = ktorStateFlow<String> { cacheControl ->
					client.get("http://test/") {
						cacheControl(cacheControl)
					}
				}
				stateFlow.test {
					val loading = awaitItem()
					assertIs<RequestState.Loading>(loading)

					val result = awaitItem()
					assertIs<RequestState.Result<String>>(result)
					assertEquals("#1", result.data)
				}
				assertEquals(1, responseHistory.size)
			}
			skipTime(8.seconds)
			run {
				val stateFlow = ktorStateFlow<String>(defaultRefreshBackoff = 0) { cacheControl ->
					client.get("http://test/") {
						cacheControl(cacheControl)
					}
				}
				stateFlow.test {
					val loading = awaitItem()
					assertIs<RequestState.Loading>(loading)
					val resultCache = awaitItem()
					assertIs<RequestState.Result<String>>(resultCache)
					assertEquals("#1", resultCache.data)

					val resultRefreshed = awaitItem()
					assertIs<RequestState.Result<String>>(resultRefreshed)
					assertEquals("#2", resultRefreshed.data)

					// Check that no further refresh events are produced immediately
					delay(1.seconds)
					ensureAllEventsConsumed()
				}
				assertEquals(2, responseHistory.size)
			}
		}
	}

	@Test
	fun staleWhileRevalidate() = runTest {
		withServer { number, request ->
			respond(
				content = "#$number",
				headers = headers {
					header(HttpHeaders.CacheControl, "max-age=10, stale-while-revalidate=100")
				}
			)
		}.testUbiquache { client ->
			run {
				val stateFlow = ktorStateFlow<String> { cacheControl ->
					client.get("http://test/") {
						cacheControl(cacheControl)
					}
				}
				stateFlow.test {
					val loading = awaitItem()
					assertIs<RequestState.Loading>(loading)

					val result = awaitItem()
					assertIs<RequestState.Result<String>>(result)
					assertEquals("#1", result.data)
				}
				assertEquals(1, responseHistory.size)
			}
			// Fresh from Cache
			skipTime(1.seconds)
			run {
				val stateFlow = ktorStateFlow<String> { cacheControl ->
					client.get("http://test/") {
						cacheControl(cacheControl)
					}
				}
				stateFlow.test {
					val loading = awaitItem()
					assertIs<RequestState.Loading>(loading)

					val result = awaitItem()
					assertIs<RequestState.Result<String>>(result)
					assertEquals("#1", result.data)
				}
			}
			// Stale from cache
			skipTime(11.seconds)
			run {
				val stateFlow = ktorStateFlow<String> { cacheControl ->
					client.get("http://test/") {
						cacheControl(cacheControl)
					}
				}
				stateFlow.test {
					val loading = awaitItem()
					assertIs<RequestState.Loading>(loading)

					val resultCache = awaitItem()
					assertIs<RequestState.Result<String>>(resultCache)
					assertEquals("#1", resultCache.data)
					val resultRefreshed = awaitItem()
					assertIs<RequestState.Result<String>>(resultRefreshed)
					assertEquals("#2", resultRefreshed.data)
				}
			}
			// Too stale to return from cache
			skipTime(111.seconds)
			run {
				val stateFlow = ktorStateFlow<String> { cacheControl ->
					client.get("http://test/") {
						cacheControl(cacheControl)
					}
				}
				stateFlow.test {
					val loading = awaitItem()
					assertIs<RequestState.Loading>(loading)

					val resultRefreshed = awaitItem()
					assertIs<RequestState.Result<String>>(resultRefreshed)
					assertEquals("#3", resultRefreshed.data)
				}
			}
			assertEquals(3, responseHistory.size)
		}
	}

	@Test
	fun fromCache_transformFailure() = runTest {
		withServer { number, request ->
			respond(
				content = if (number == 1) {
					"#$number"
				} else {
					"$$number"
				},
				headers = headers {
					header(HttpHeaders.CacheControl, "max-age=10, stale-while-revalidate=100")
				}
			)
		}.testUbiquache { client ->
			run {
				val stateFlowInitial = ktorStateFlow<String>(defaultRefreshBackoff = 0) { cacheControl ->
					client.get("http://test/") {
						cacheControl(cacheControl)
					}
				}
				stateFlowInitial.test {
					run {
						val loading = awaitItem()
						assertIs<RequestState.Loading>(loading)

						val result = awaitItem()
						assertIs<RequestState.Result<String>>(result)
						assertEquals("#1", result.data)
					}
				}

				// Simulate "App update", expects different format ($ prefix instead of #)
				val resultTransform: suspend (HttpResponse) -> Long = { response ->
					response.bodyAsText().removePrefix("$").toLong()
				}
				val stateFlowUpdated =
					ktorStateFlow<Long>(defaultRefreshBackoff = 0, resultTransform = resultTransform) { cacheControl ->
						client.get("http://test/") {
							cacheControl(cacheControl)
						}
					}

				stateFlowUpdated.test {
					run {
						val loading = awaitItem()
						assertIs<RequestState.Loading>(loading)
						val error = awaitItem()
						assertIs<RequestState.Error>(error)
						assertIs<NumberFormatException>(error.exception)
						// force reload
						error.retry()
					}
					run {
						val loading = awaitItem()
						assertIs<RequestState.Loading>(loading)
						val result = awaitItem()
						assertIs<RequestState.Result<Long>>(result)
						assertEquals(2, result.data)
					}
				}
				assertEquals(2, responseHistory.size)
			}
		}
	}

	@Test
	fun fromCache_stale_transformFailure() = runTest {
		withServer { number, request ->
			respond(
				content = if (number == 1) {
					"#$number"
				} else {
					"$$number"
				},
				headers = headers {
					header(HttpHeaders.CacheControl, "max-age=10, stale-while-revalidate=100")
				}
			)
		}.testUbiquache { client ->
			run {
				val stateFlowInitial = ktorStateFlow<String>(defaultRefreshBackoff = 0) { cacheControl ->
					client.get("http://test/") {
						cacheControl(cacheControl)
					}
				}
				stateFlowInitial.test {
					run {
						val loading = awaitItem()
						assertIs<RequestState.Loading>(loading)

						val result = awaitItem()
						assertIs<RequestState.Result<String>>(result)
						assertEquals("#1", result.data)
					}
				}

				// Wait for cache entry to become stale
				skipTime(11.seconds)

				// Simulate "App update", expects different format ($ prefix instead of #)
				val resultTransform: suspend (HttpResponse) -> Long = { response ->
					response.bodyAsText().removePrefix("$").toLong()
				}
				val stateFlowUpdated =
					ktorStateFlow<Long>(defaultRefreshBackoff = 0, resultTransform = resultTransform) { cacheControl ->
						client.get("http://test/") {
							cacheControl(cacheControl)
						}
					}

				// For a stale cache entry, the error transform is suppressed
				stateFlowUpdated.test {
					run {
						val loading = awaitItem()
						assertIs<RequestState.Loading>(loading)
						val result = awaitItem()
						assertIs<RequestState.Result<Long>>(result)
						assertEquals(2, result.data)
					}
				}
				assertEquals(2, responseHistory.size)
			}
		}
	}

	@Test
	fun repeatedRequest() = runTest {
		withServer { number, request ->
			respond(
				content = "#$number",
				headers = headers {
					header(HttpHeaders.Expires, GMTDate(now() + 1000L).toHttpDateString())
				}
			)
		}.testUbiquache { client ->
			run {
				val stateFlow = ktorStateFlow<String>(defaultRefreshBackoff = 0) { cacheControl ->
					client.get("http://test/") {
						cacheControl(cacheControl)
					}
				}
				stateFlow.test {
					val loading = awaitItem()
					assertIs<RequestState.Loading>(loading)
					run {
						val result = awaitItem()
						assertIs<RequestState.Result<String>>(result)
						assertEquals("#1", result.data)
					}
					run {
						val result = awaitItem()
						assertIs<RequestState.Result<String>>(result)
						assertEquals("#2", result.data)
					}
					// Check that no further refresh events are produced immediately
					delay(1.seconds)
					ensureAllEventsConsumed()
				}
				assertEquals(2, responseHistory.size)
			}
		}
	}

	@Test
	fun forceReload() = runTest {
		withServer { number, request ->
			respond(
				content = "#$number",
				headers = headers {
					header(HttpHeaders.Expires, GMTDate(now() + 9000L).toHttpDateString())
				}
			)
		}.testUbiquache { client ->
			run {
				val stateFlow = ktorStateFlow<String>(defaultRefreshBackoff = 0) { cacheControl ->
					client.get("http://test/") {
						cacheControl(cacheControl)
					}
				}
				stateFlow.test {
					run {
						val loading = awaitItem()
						assertIs<RequestState.Loading>(loading)

						val result = awaitItem()
						assertIs<RequestState.Result<String>>(result)
						assertEquals("#1", result.data)
					}

					stateFlow.forceReload()

					run {
						val loading = awaitItem()
						assertIs<RequestState.Loading>(loading)

						val result = awaitItem()
						assertIs<RequestState.Result<String>>(result)
						assertEquals("#2", result.data)
					}
				}
				assertEquals(2, responseHistory.size)
			}
		}
	}

	@Test
	fun reload_cached() = runTest {
		withServer { number, request ->
			respond(
				content = "#$number",
				headers = headers {
					header(HttpHeaders.Expires, GMTDate(now() + 9000L).toHttpDateString())
				}
			)
		}.testUbiquache { client ->
			run {
				val stateFlow = ktorStateFlow<String>(defaultRefreshBackoff = 0) { cacheControl ->
					client.get("http://test/") {
						cacheControl(cacheControl)
					}
				}
				stateFlow.test {
					run {
						val loading = awaitItem()
						assertIs<RequestState.Loading>(loading)

						val result = awaitItem()
						assertIs<RequestState.Result<String>>(result)
						assertEquals("#1", result.data)
					}

					stateFlow.reload()

					run {
						val loading = awaitItem()
						assertIs<RequestState.Loading>(loading)

						val result = awaitItem()
						assertIs<RequestState.Result<String>>(result)
						assertEquals("#1", result.data)
					}
				}
				assertEquals(1, responseHistory.size)
			}
		}
	}

	@Test
	fun reload_changingParameter() = runTest {
		withServer { number, request ->
			val param = request.url.parameters["param"] ?: fail()
			respond(
				content = "p$param",
				headers = headers {
					header(HttpHeaders.Expires, GMTDate(now() + 9000L).toHttpDateString())
				}
			)
		}.testUbiquache { client ->
			run {
				var param = 1
				val stateFlow = ktorStateFlow<String>(defaultRefreshBackoff = 0) { cacheControl ->
					client.get("http://test/?param=$param") {
						cacheControl(cacheControl)
					}
				}
				stateFlow.test {
					run {
						val loading = awaitItem()
						assertIs<RequestState.Loading>(loading)

						val result = awaitItem()
						assertIs<RequestState.Result<String>>(result)
						assertEquals("p1", result.data)
					}

					param++
					stateFlow.reload()

					run {
						val loading = awaitItem()
						assertIs<RequestState.Loading>(loading)

						val result = awaitItem()
						assertIs<RequestState.Result<String>>(result)
						assertEquals("p2", result.data)
					}
				}
				assertEquals(2, responseHistory.size)
			}
		}
	}

	@Test
	fun connectionError() = runTest {
		var triggeredConnectionException = false
		withServer { number, request ->
			triggeredConnectionException = true
			throw SocketTimeoutException("emulate connection error")
		}.testUbiquache { client ->
			val stateFlow = ktorStateFlow<String> { cacheControl ->
				client.get("http://test/") {
					cacheControl(cacheControl)
				}
			}

			stateFlow.test {
				val loading = awaitItem()
				assertIs<RequestState.Loading>(loading)

				val result = awaitItem()
				assertIs<RequestState.Error>(result)
				assertIs<SocketTimeoutException>(result.exception)
			}

			assertTrue(triggeredConnectionException)
			assertEquals(0, responseHistory.size)
		}
	}

	@Test
	fun postRequest() = runTest {
		withServer { number, request ->
			respond(
				content = "post",
			)
		}.testUbiquache { client ->
			val stateFlow = ktorStateFlow<String> { cacheControl ->
				client.post("http://test/") {
					cacheControl(cacheControl)
				}
			}

			stateFlow.test {
				val loading = awaitItem()
				assertIs<RequestState.Loading>(loading)

				val result = awaitItem()
				assertIs<RequestState.Result<String>>(result)
				assertEquals("post", result.data)
			}

			assertEquals(1, responseHistory.size)
		}
	}

	@Test
	fun initialValue() = runTest {
		withServer { _, _ ->
			fail("Should not be called")
		}.testUbiquache { client ->
			val stateFlow = ktorStateFlow<String> { cacheControl ->
				client.get("http://test/") {
					fail("Should not be called")
				}
			}

			assertIs<RequestState.Loading>(stateFlow.value)
		}
	}

	@Test
	fun resetAfterUnsubscribe() = runBlocking {
		// runTest() doesn't work, as the KtorStateFlow cleanup job is completely independent of the test scope
		withServer { _, _ ->
			respondOk()
		}.testUbiquache { client ->
			val stateFlow = ktorStateFlow<String> { cacheControl ->
				client.get("http://test/") {
					cacheControl(cacheControl)
				}
			}

			stateFlow.test {
				val loading = awaitItem()
				assertIs<RequestState.Loading>(loading)

				val result = awaitItem()
				assertIs<RequestState.Result<String>>(result)
			}

			delay(CANCELLATION_DELAY + 500)

			assertIs<RequestState.Loading>(stateFlow.value)

			assertEquals(1, responseHistory.size)
		}
	}

}
