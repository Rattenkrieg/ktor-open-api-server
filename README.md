# ktor-open-api-server

Type-safe routing for Ktor with automatic OpenAPI 3.1.0 spec generation.

Requests and responses are modeled as data classes. The library extracts path/query/header parameters, deserializes bodies, resolves authentication principals, and generates the OpenAPI spec — all from the type signatures.

## Setup

```kotlin
install(ContentNegotiation) { json(json) }
install(OpenApi) {
    spec = OpenApiSpec(info = Info(title = "My API", version = "1.0.0"))
    json = json                  // your kotlinx.serialization Json instance
}

routing {
    serveOpenApiSpec("/openapi.json")  // mount wherever you want (behind auth, under a prefix, etc.)
    // ... your routes
}
```

## Defining routes

```kotlin
@Serializable
data class UserData(val email: String, val name: String)

@Serializable
data class UserResponse(val id: String, val email: String) : OkResponsePayload()

data class CreateUserPayload(
    val companyId: PathParam,
    val body: Body<UserData>,
) : RequestPayload

routing {
    route("/companies/{companyId}/users") {
        post<CreateUserPayload, UserResponse> {
            val data = payload.body.value()
            UserResponse(id = "1", email = data.email)
        }
    }
}
```

The handler receives `TypedContext<P>` where `payload` is fully extracted and typed. The return type determines the response status code and schema.

## Request payload items

| Type | Maps to | OpenAPI |
|---|---|---|
| `PathParam` | Path segment `{name}` | `in: path` |
| `QueryParam` | `?name=value` | `in: query` |
| `QueryParam?` | Optional query param | `in: query, required: false` |
| `IntQueryParam` | `?name=42` parsed as `Int` | `in: query, type: number, format: int32` |
| `LongQueryParam` | `?name=42` parsed as `Long` | `in: query, type: number, format: int64` |
| `QueryParamList` | `?name=a&name=b` | `in: query, type: array` |
| `HeaderParam` | Request header | `in: header` |
| `CookieParam` | Request cookie | *(not in spec)* |
| `Body<T>` | JSON request body | `requestBody` with schema of `T` |
| `Body<T>?` | Optional JSON body | `requestBody, required: false` |
| `Principal<T>` | Ktor auth principal | *(not in spec — security scheme instead)* |
| `AcceptHeader` | `Accept` header values | *(not in spec)* |
| `MultipartBody` | Multipart form data | `multipart/form-data` |
| `QueryParams` | All query params as map | *(not in spec)* |
| `RequestOrigin` | Connection info | *(not in spec)* |

Parameter names default to the Kotlin property name. Override with `@Name`:

```kotlin
data class MyPayload(
    @Name("X-Request-Id") val requestId: HeaderParam,
    @Name("page_size") val pageSize: QueryParam?,
) : RequestPayload
```

A missing required query param, header or cookie throws `MissingRequestParameterException`.
An `IntQueryParam` or `LongQueryParam` that does not parse, or a cookie with a bad percent escape, throws
`ParameterConversionException`. Both extend `BadRequestException`, so ktor answers 400 by default. Without a
`StatusPages` handler, the 400 body is the exception message, for example
`Request parameter session_id couldn't be parsed/converted to cookie`.

A `Body<T>?` is `null` only when the request has no body: no byte arrives and no `Content-Length` above 0 announces
one, with or without a `Content-Type`. A body that cannot be read as `T`, a JSON `null` and white space included, fails
with the same exception as on a route that takes a `Body<T>`. Two cases still give `null`: a chunked request whose
connection drops before the first chunk, which Netty reports as an empty body, and a chunked body that a plugin read
first and replays without a `Content-Type` a converter takes, or as a JSON `null`.

A `PathParam` whose name is not a `{name}` segment of the route and a missing `Principal` throw
`IllegalStateException` (500), because both are server wiring errors. A `PathParam` for an optional `{name?}` segment
throws the same error when the request leaves the segment out, so a client can cause this 500.

## Response types

### Direct serializable response

The simplest form — a `@Serializable` class extending a status code base:

```kotlin
@Serializable
data class UserResponse(val id: String, val email: String) : OkResponsePayload()

@Serializable
data class CreatedUser(val id: String) : CreatedResponsePayload()
```

### Wrapper responses with `Ok<T>` / `Created<T>`

For responses that are just a body with no headers or cookies:

```kotlin
get<ListPayload, Ok<List<UserResponse>>> {
    Ok(listOf(UserResponse("1", "alice@co.com")))
}
```

### Responses with headers or cookies

```kotlin
data class ExportResponse(
    val body: ResponseBody<UserResponse>,
    @Name("X-Request-Id") val requestId: ResponseHeader,
) : OkResponsePayload()
```

```kotlin
data class AuthResponse(
    val body: ResponseBody<TokenData>,
    @Name("session") val sessionCookie: ResponseCookie,
) : OkResponsePayload()
```

`ResponseCookie` supports `path`, `maxAge`, `expires`, `httpOnly`, `secure`, `encoding`.

### Sealed responses (multiple status codes)

```kotlin
sealed interface CreateResult : ResponsePayload {
    @Serializable
    data class Success(val id: String) : CreatedResponsePayload(), CreateResult
    data class Duplicate(val body: ResponseBody<ErrorInfo>) : BadRequestResponsePayload(), CreateResult
    object Gone : NoContentResponsePayload(), CreateResult
}

post<CreatePayload, CreateResult> {
    when {
        exists -> CreateResult.Duplicate(ResponseBody(ErrorInfo("already exists")))
        deleted -> CreateResult.Gone
        else -> CreateResult.Success(id = newId)
    }
}
```

The spec will contain entries for all variants (201, 400, 204).

### Stream and redirect responses

```kotlin
// File download
post<ExportPayload, ByteStreamResponse> {
    ByteStreamResponse(ContentType.Text.CSV, fileName = "report.csv") {
        write(csvBytes)
    }
}

// Redirect
get<LinkPayload, RedirectResponse> {
    RedirectResponse(url = "https://example.com", permanent = false)
}
```

Stream classes are `open`, so they work in sealed interfaces too:

```kotlin
sealed interface LinkResult : ResponsePayload {
    class Found(url: String) : RedirectResponse(url, permanent = false), LinkResult
    object Missing : NotFoundResponsePayload(), LinkResult
}
```

### Status code base classes

Extend one of the provided base classes to set the status code:

| Class | Status |
|---|---|
| `OkResponsePayload` | 200 |
| `CreatedResponsePayload` | 201 |
| `AcceptedResponsePayload` | 202 |
| `NoContentResponsePayload` | 204 |
| `BadRequestResponsePayload` | 400 |
| `NotFoundResponsePayload` | 404 |
| `InternalServerErrorResponsePayload` | 500 |

For other status codes, override `statusCode` directly on `ResponsePayload`:

```kotlin
data class CustomResponse(
    val body: ResponseBody<MyData>,
    override val statusCode: HttpStatusCode = HttpStatusCode.MultiStatus,
) : ResponsePayload
```

## Authentication and security

Security schemes are detected automatically from Ktor's `authenticate` blocks:

```kotlin
install(Authentication) {
    bearer("api-token") { /* ... */ }
}

routing {
    authenticate("api-token") {
        get<MyPayload, MyResponse> { /* ... */ }
    }
}
```

The generated spec will include `security: [{"api-token": []}]` on the operation. Register schemes in the spec:

```kotlin
install(OpenApi) {
    spec = OpenApiSpec(
        info = Info(title = "My API", version = "1.0.0"),
        components = Components(
            securitySchemes = mutableMapOf(
                "api-token" to SecurityScheme(type = "http", scheme = "bearer"),
            )
        ),
    )
}
```

## Raw call access

When you need the underlying `ApplicationCall` (e.g., for features not yet modeled as payload items):

```kotlin
@OptIn(RawCallAccess::class)
post<MyPayload, MyResponse> {
    val ip = call.request.origin.remoteHost
    MyResponse(ip)
}
```

This is an explicit opt-in — the compiler warns you.

## Schema generation

Schemas are generated from `@Serializable` types using `kotlinx.serialization` descriptors. This means the OpenAPI schema matches the actual JSON wire format, including:

- `@SerialName` — custom field/class names
- `@Transient` — excluded fields
- `@EncodeDefault(NEVER)` — optional fields
- `@Contextual` — resolved via `SerializersModule`, well-known fallbacks, or `customTypes`
- Inline value classes — unwrapped automatically
- Sealed classes — `anyOf` with the discriminator kotlinx writes: `@JsonClassDiscriminator` on the parent, else `classDiscriminator` (default `type`). When a parent tags a variant with a name other than the one the variant inherits, that parent gets its own `<Parent>.<Variant>` component. Spec generation fails at startup for `ClassDiscriminatorMode.NONE`, for `useArrayPolymorphism`, and for a variant property named like the discriminator. Under `ClassDiscriminatorMode.ALL_JSON_OBJECTS`, kotlinx also writes the discriminator into plain objects, and their schemas do not list it.

A property without a default is required, also when it is nullable: kotlinx writes its `null` and does not decode without it. Under `explicitNulls = false` kotlinx decodes a missing nullable property as `null`, so there a nullable property is optional. A property with a default is optional, also with `@EncodeDefault`, because a request can leave it out, unless it is `@Required`. The rule reads the `json` given to `install(OpenApi)`, so give it the same `Json` as `ContentNegotiation`. For a hand-written serializer the rule follows its descriptor: mark an element the serializer can leave out with `isOptional = true`.

A component takes the serial name of its class without the package, so `com.example.Outer.Inner` becomes `OuterInner`. When another class already has that name, it takes a longer name, usually the qualified name without dots. When that is taken too, it takes `<name>_<hex>`, where `<hex>` is a hash of the class identity (its qualified name, plus the discriminator and parent for a sealed variant).

When a body type's descriptor throws, for example from a hand-written serializer, the plugin logs a warning and builds the schema of that type from Kotlin reflection. Its components are named after the Kotlin classes, not their `@SerialName`, and their properties follow the class with `@SerialName` and `@Transient` applied, not the serializer, so they can differ from the wire format. A part that reflection cannot describe becomes `{"type": "object"}`.

### `@Contextual` types

Fields annotated with `@Contextual` (e.g., `UUID`, `Instant`) are resolved in this order:

1. **`SerializersModule`** — if a contextual serializer is registered, its descriptor drives the schema
2. **Well-known fallbacks** — `UUID` (string/uuid), `Instant` (string/date-time), `LocalDate` (string/date), `LocalDateTime` and `OffsetDateTime` (string/date-time)
3. **`customTypes`** — explicit overrides configured at install time
4. **Fallback** — `{type: "object"}` if none of the above match

For most projects, the well-known fallbacks are sufficient. Use `customTypes` for domain-specific contextual types:

```kotlin
install(OpenApi) {
    customTypes = mapOf(
        typeOf<Money>() to TypeDefinition(type = "integer", format = "int64"),
    )
}
```

## Auto-tagging

Wrap resources to auto-tag all their operations:

```kotlin
fun Application.configureRouting() {
    routing {
        tagged("Users") {
            route("/users") {
                get<ListPayload, Ok<List<UserResponse>>> { /* ... */ }
            }
        }
    }
}
```
