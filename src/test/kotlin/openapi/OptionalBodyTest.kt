package openapi

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.ShouldSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.defaultExceptionStatusCode
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.ApplicationReceivePipeline
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.withTimeoutOrNull
import openapi.oas.Info
import openapi.oas.OpenApiSpec

data class OptionalBodyPayload(val body: Body<UserData>?) : RequestPayload

data class RequiredBodyPayload(val body: Body<UserData>) : RequestPayload

private data class Answers(val optional: String, val required: String)

private const val USER = """{"email":"a@b.com","name":"Test"}"""
private const val UNREADABLE = "400 BadRequestException: Failed to convert request body to class openapi.UserData"
private const val UNSUPPORTED =
    "415 CannotTransformContentToTypeException: Cannot transform this request's content to openapi.UserData"

private class RawContent(
    private val channel: ByteReadChannel,
    override val contentType: ContentType?,
    override val contentLength: Long?,
    chunked: Boolean,
) : OutgoingContent.ReadChannelContent() {
    override val headers = if (chunked) headersOf(HttpHeaders.TransferEncoding, "chunked") else headersOf()

    override fun readFrom() = channel
}

private fun sized(body: String, contentType: ContentType?, length: Int = body.length): () -> OutgoingContent =
    { RawContent(ByteReadChannel(body), contentType, length.toLong(), chunked = false) }

private fun chunked(body: String, contentType: ContentType?): () -> OutgoingContent =
    { RawContent(ByteReadChannel(body), contentType, contentLength = null, chunked = true) }

private fun unframed(body: String, contentType: ContentType?): () -> OutgoingContent =
    { RawContent(ByteReadChannel(body), contentType, contentLength = null, chunked = false) }

private suspend fun answersTo(content: () -> OutgoingContent, setup: Application.() -> Unit = {}): Answers {
    var answers: Answers? = null
    testApplication {
        install(ContentNegotiation) { json() }
        install(OpenApi) { spec = OpenApiSpec(info = Info(title = "Test API", version = "1.0.0")) }
        install(StatusPages) {
            exception<Throwable> { call, cause ->
                val status = defaultExceptionStatusCode(cause) ?: HttpStatusCode.InternalServerError
                call.respondText("${cause::class.simpleName}: ${cause.message}", status = status)
            }
        }
        routing {
            post<OptionalBodyPayload, Ok<String>>("/optional") { Ok(payload.body?.value()?.email ?: "no body") }
            post<RequiredBodyPayload, Ok<String>>("/required") { Ok(payload.body.value().email) }
        }
        application { setup() }
        suspend fun answer(path: String) = client.post("/$path") { setBody(content()) }
            .let { "${it.status.value} ${it.bodyAsText()}" }
        answers = Answers(optional = answer("optional"), required = answer("required"))
    }
    return checkNotNull(answers)
}

class OptionalBodyTest : ShouldSpec({

    val json = ContentType.Application.Json

    context("a request that carries no body") {
        mapOf(
            "Content-Length 0 without a Content-Type" to sized("", contentType = null),
            "Content-Length 0 with a Content-Type" to sized("", json),
            "no length and no transfer encoding, without a Content-Type" to unframed("", contentType = null),
            "no length and no transfer encoding, with a Content-Type" to unframed("", json),
            "a chunked body with no bytes, without a Content-Type" to chunked("", contentType = null),
            "a chunked body with no bytes, with a Content-Type" to chunked("", json),
        ).forEach { (case, content) ->
            should("give an optional body as null: $case") {
                answersTo(content).optional shouldBe """200 "no body""""
            }
        }
    }

    context("a readable body") {
        mapOf(
            "with its length" to sized(USER, json),
            "chunked" to chunked(USER, json),
            "with no length and no transfer encoding, as HTTP/2 allows" to unframed(USER, json),
        ).forEach { (case, content) ->
            should("reach an optional body: $case") {
                answersTo(content) shouldBe Answers("""200 "a@b.com"""", """200 "a@b.com"""")
            }
        }
    }

    context("a body that cannot be read") {
        mapOf(
            "cut off" to (sized(USER.dropLast(8), json, length = USER.length) to UNREADABLE),
            "cut off before its first byte" to (sized("", json, length = USER.length) to UNREADABLE),
            "cut off in a chunked request" to (chunked(USER.dropLast(8), json) to UNREADABLE),
            "with a value of another type" to (sized("""{"email":{},"name":"Test"}""", json) to UNREADABLE),
            "without a required field" to (sized("""{"email":"a@b.com"}""", json) to UNREADABLE),
            "a JSON null" to (sized("null", json) to UNREADABLE),
            "only white space" to (sized(" \n", json) to UNREADABLE),
            "without a Content-Type" to (sized(USER, contentType = null) to UNSUPPORTED),
            "of a Content-Type with no converter" to (sized(USER, ContentType.Text.Plain) to UNSUPPORTED),
            "chunked and without a Content-Type" to (chunked(USER, contentType = null) to UNSUPPORTED),
        ).forEach { (case, request) ->
            val (content, failure) = request
            should("fail an optional body as it fails a required one: $case") {
                answersTo(content) shouldBe Answers(optional = failure, required = failure)
            }
        }
    }

    context("a body a plugin has read before the route") {
        fun Application.readFirst(replay: Boolean) {
            var read: String? = null
            if (replay) {
                receivePipeline.intercept(ApplicationReceivePipeline.Before) {
                    read?.let { proceedWith(ByteReadChannel(it)) }
                }
            }
            intercept(ApplicationCallPipeline.Plugins) {
                read = null
                read = call.receiveText()
            }
        }

        should("reach an optional body when the plugin replays it") {
            answersTo(chunked(USER, json)) { readFirst(replay = true) } shouldBe
                Answers("""200 "a@b.com"""", """200 "a@b.com"""")
        }

        should("fail an optional body that is replayed and cannot be read") {
            answersTo(chunked(USER.dropLast(8), json)) { readFirst(replay = true) } shouldBe
                Answers(UNREADABLE, UNREADABLE)
        }

        should("give an optional body as null when the plugin replays nothing") {
            answersTo(chunked("", contentType = null)) { readFirst(replay = true) }.optional shouldBe
                """200 "no body""""
        }

        should("fail an optional body when the plugin does not replay it") {
            val consumed = "500 RequestAlreadyConsumedException: Request body has already been consumed (received)."
            answersTo(chunked(USER, json)) { readFirst(replay = false) } shouldBe Answers(consumed, consumed)
        }
    }

    should("not run the handler when the call is cancelled while an optional body is awaited") {
        listOf("", USER.dropLast(8)).forEach { received ->
            var handled = false
            testApplication {
                install(ContentNegotiation) { json() }
                install(OpenApi) { spec = OpenApiSpec(info = Info(title = "Test API", version = "1.0.0")) }
                application {
                    intercept(ApplicationCallPipeline.Plugins) {
                        withTimeoutOrNull(100) { proceed() } ?: call.respond(HttpStatusCode.RequestTimeout)
                    }
                }
                routing {
                    post<OptionalBodyPayload, SimpleResult.Done>("/optional") {
                        handled = true
                        SimpleResult.Done
                    }
                }
                val stalled = ByteChannel(autoFlush = true).apply { writeStringUtf8(received) }
                client.post("/optional") { setBody(RawContent(stalled, json, contentLength = null, chunked = true)) }
            }
            withClue("after \"$received\"") { handled shouldBe false }
        }
    }
})
