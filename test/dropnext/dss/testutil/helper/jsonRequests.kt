package dropnext.dss.testutil.helper

import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.contentType


/**
 * A JSON request as the monolith sends one: a DTO is encoded by the client's content negotiation (`AppJson` in
 * `withDssApp`), a `String` goes out as written, for the cases that pin what a hand-written body may leave out.
 *
 * Inline and reified because `setBody` reads the body's type there: a body passed on as `Any` would lose its serializer.
 * [block] adds what a case is about, such as a header.
 */
internal suspend inline fun <reified T> HttpClient.postJson(
  path: String,
  body: T,
  crossinline block: HttpRequestBuilder.() -> Unit = {},
): HttpResponse = post(path) {
  block()
  contentType(ContentType.Application.Json)
  setBody(body)
}

/** The `PUT` twin of [postJson]. */
internal suspend inline fun <reified T> HttpClient.putJson(
  path: String,
  body: T,
  crossinline block: HttpRequestBuilder.() -> Unit = {},
): HttpResponse = put(path) {
  block()
  contentType(ContentType.Application.Json)
  setBody(body)
}
