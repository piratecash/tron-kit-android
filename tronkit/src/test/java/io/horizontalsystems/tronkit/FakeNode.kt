package io.horizontalsystems.tronkit

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Answers the bodies set per path; any other path gets a 503. */
internal class FakeNode {
    class Received(val path: String, val body: String)

    val answers = ConcurrentHashMap<String, MockResponse>()
    val received = CopyOnWriteArrayList<Received>()
    val server = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                received.add(Received(path, request.body.clone().readUtf8()))
                return answers[path] ?: MockResponse().setResponseCode(503)
            }
        }
        start()
    }
    val url = server.url("/").toUrl()

    fun answer(path: String, body: String) {
        answers[path] = MockResponse().addHeader("Content-Type", "application/json").setBody(body)
    }

    fun takeRequest(): RecordedRequest =
        server.takeRequest(1, TimeUnit.SECONDS) ?: throw AssertionError("no request")
}
