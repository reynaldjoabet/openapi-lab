# openapi-lab

Notes on how an OpenAPI document becomes a type-safe Scala client (sttp4 + jsoniter): what the
spec fixes, how parameters reach the wire, and which code is written by the generator versus by the
Scala compiler.

## Contents

- [Parameter serialization](#parameter-serialization)
- [From value to wire text](#from-value-to-wire-text)
- [Type names and `$ref`](#type-names-and-ref)
- [Components](#components)
- [Security schemes](#security-schemes)
- [The pipeline](#the-pipeline)
- [Stage 1: the generator writes text](#stage-1-the-generator-writes-text)
- [Stage 2: the Scala compiler writes the rest](#stage-2-the-scala-compiler-writes-the-rest)
- [Why the work is split](#why-the-work-is-split)
- [JSON as bytes](#json-as-bytes)

## Parameter serialization

The OpenAPI spec defines two ways to serialize a parameter:

| Mechanism | How it works |
| --- | --- |
| **Schema + style** | Fixed rules: each parameter is serialized from its `schema` plus `style`, `explode` and `allowReserved`, per [RFC 6570](https://www.rfc-editor.org/rfc/rfc6570). Client and server agree without any custom code. |
| **`content`** | For anything else, a parameter can use a media type instead (e.g. `content: application/json`) to get a different serialization. The generator supports this (`queryJson`, `headerJson`, and so on). |

### Locations and styles

`in` has four values in OpenAPI 3.0 and 3.1. Each one has its own allowed styles:

| `in` | Allowed `style` | Default `style` | Default `explode` | `required` |
| --- | --- | --- | --- | --- |
| `path` | `simple`, `label`, `matrix` | `simple` | `false` | must be `true` |
| `query` | `form`, `spaceDelimited`, `pipeDelimited`, `deepObject` | `form` | `true` | optional |
| `header` | `simple` | `simple` | `false` | optional |
| `cookie` | `form` | `form` | `true` | optional |

`explode` defaults to `true` only when the style is `form`, which is why the default differs per
location.

OpenAPI 3.2 adds `in: querystring`, for the whole query string as one value, and `style: cookie`
for cookies (where `explode` also defaults to `true`).

### Path parameters

A path parameter has these options in OpenAPI 3.0 and 3.1:

| Option | Values | Default |
| --- | --- | --- |
| `required` | must be `true` | none: a path parameter is always required |
| `style` | `simple`, `label`, `matrix` | `simple` |
| `explode` | `true`, `false` | `false` |
| `schema` or `content` | a schema, or a media type such as `application/json` | none: one of the two is needed |

> [!NOTE]
> `allowReserved` doesn't apply to path parameters in these versions; it is only for query
> parameters.

### What each style sends

With the path `/users/{id}` and `id = 5`, `id = [3, 4, 5]` or
`id = {"role": "admin", "firstName": "Alex"}`:

| `style` | `explode` | `5` | `[3,4,5]` | object |
| --- | --- | --- | --- | --- |
| `simple` | `false` | `/users/5` | `/users/3,4,5` | `/users/role,admin,firstName,Alex` |
| `simple` | `true` | `/users/5` | `/users/3,4,5` | `/users/role=admin,firstName=Alex` |
| `label` | `false` | `/users/.5` | `/users/.3,4,5` | `/users/.role,admin,firstName,Alex` |
| `label` | `true` | `/users/.5` | `/users/.3.4.5` | `/users/.role=admin.firstName=Alex` |
| `matrix` | `false` | `/users/;id=5` | `/users/;id=3,4,5` | `/users/;id=role,admin,firstName,Alex` |
| `matrix` | `true` | `/users/;id=5` | `/users/;id=3;id=4;id=5` | `/users/;role=admin;firstName=Alex` |

> [!WARNING]
> The `label`, `explode: false` row follows OpenAPI 3.0.4 and 3.1.1. Versions 3.0.3 and 3.1.0 show
> dots between the values instead (for example `/users/.3.4.5`).

### Cookie parameters

```yaml
parameters:
  - name: id
    in: cookie
    required: false        # optional
    style: form            # the only style in 3.0/3.1
    explode: true          # the default for form
    schema:
      type: array
      items: { type: integer }
```

What each setting puts in the `Cookie` header:

| `style` | `explode` | `5` | `[3,4,5]` | `{"role":"admin","firstName":"Alex"}` |
| --- | --- | --- | --- | --- |
| `form` | `true` | `id=5` | `id=3&id=4&id=5` | `role=admin&firstName=Alex` |
| `form` | `false` | `id=5` | `id=3,4,5` | `id=role,admin,firstName,Alex` |
| `cookie` (3.2) | `true` | `id=5` | `id=3; id=4; id=5` | `role=admin; firstName=Alex` |
| `cookie` (3.2) | `false` | `id=5` | `id=3,4,5` | `id=role,admin,firstName,Alex` |

> [!WARNING]
> `style: form` with `explode: true` is wrong for arrays and objects in a cookie: it joins the pairs
> with `&`, but cookies are separated by `; `. On 3.2, use `style: cookie`. On 3.0 and 3.1, set
> `explode: false`, which sends a single comma-separated value. See "Appendix D" of the
> [3.2.0 spec](https://spec.openapis.org/oas/v3.2.0.html).

### `style` versus `format`

| | `style` | `format` |
| --- | --- | --- |
| **Belongs to** | the parameter (or a multipart / form encoding) | the schema |
| **Answers** | how is the value laid out in the URL, header or cookie? | what kind of value is it, more precisely than `type`? |
| **Examples** | `simple`, `label`, `matrix`, `form`, `deepObject` | `int64`, `date-time`, `uuid`, `byte`, `email` |
| **Affects in our generated code** | the encoding: `/users/.3.4.5` instead of `/users/3,4,5` | the Scala type: `Long`, `OffsetDateTime`, `UUID`, `Array[Byte]` |

Both can appear on the same parameter:

```yaml
- name: ids
  in: path
  required: true
  style: label            # parameter: how to write it  -> /users/.3.4.5
  explode: true
  schema:
    type: array
    items:
      type: integer
      format: int64       # schema: what each item is   -> Seq[Long]
```

## From value to wire text

```text
  your value (T)  --ParamEncoder[T]-->  ParamValue  --ParamSerializer-->  wire text
                    what the value is                 how it's laid out
                    (scalar/items/fields)             for this location,
                                                      style and explode
```

- **`ParamEncoder`** turns a Scala value into a `ParamValue`: a scalar, a list of items, or a set of
  fields. You can supply your own for a custom type.
- **`ParamSerializer`** takes that `ParamValue` and writes it out for one location, `style` and
  `explode` setting, with the right percent-encoding. For example, `color=blue,black` or
  `color[R]=100`.

## Type names and `$ref`

A key under `components.schemas` is the type's name, and `$ref` points to it:

```yaml
components:
  schemas:
    Direction:                 # <- this key is the type's name
      type: string
      enum: [in, out]
    Rule:
      type: object
      properties:
        direction:
          $ref: '#/components/schemas/Direction'   # <- points to it
```

## Components

Under `components` there are 10 sections in OpenAPI 3.1, and OpenAPI 3.2 adds one more. Each is a
map from a name to a reusable object, referenced with `$ref: '#/components/<section>/<name>'`.

| Section | Holds | Version |
| --- | --- | --- |
| `schemas` | Data types: objects, enums, `oneOf` / `anyOf` / `allOf`, arrays | 3.0+ |
| `responses` | Whole responses: `description`, `headers`, `content` per media type | 3.0+ |
| `parameters` | Path, query, header or cookie parameters, with `style` / `explode` | 3.0+ |
| `examples` | Named example values | 3.0+ |
| `requestBodies` | Request bodies: `content` per media type, `required` | 3.0+ |
| `headers` | Response headers, and per-part headers in multipart encoding | 3.0+ |
| `securitySchemes` | Auth: `apiKey`, `http` (basic or bearer), `oauth2`, `openIdConnect`, `mutualTLS` (`mutualTLS` is 3.1+) | 3.0+ |
| `links` | Ways to use values from one response as inputs to another operation | 3.0+ |
| `callbacks` | Requests the server makes back to the client | 3.0+ |
| `pathItems` | Reusable path items, used by `paths` and `webhooks` | 3.1+ |
| `mediaTypes` | Reusable Media Type Objects | 3.2+ |

## Security schemes

A scheme is declared under `components.securitySchemes` and applied with `security`, either on one
operation or at the root for every operation. The list after the scheme name is the scopes required.

### OAuth2: authorization code

`refreshUrl` is optional.

```yaml
components:
  securitySchemes:
    oauthCode:
      type: oauth2
      flows:
        authorizationCode:
          authorizationUrl: https://auth.example.com/oauth/authorize
          tokenUrl: https://auth.example.com/oauth/token
          refreshUrl: https://auth.example.com/oauth/refresh   # optional
          scopes:
            pets:read: Read pets
            pets:write: Create and update pets
paths:
  /pets:
    get:
      security:
        - oauthCode: [pets:read]
```

### OAuth2: client credentials

Here `security` is at the root, so it applies to every operation that doesn't override it.

```yaml
components:
  securitySchemes:
    oauthClient:
      type: oauth2
      flows:
        clientCredentials:
          tokenUrl: https://auth.example.com/oauth/token
          scopes:
            reports:read: Read reports
security:
  - oauthClient: [reports:read]
```

### OpenID Connect

The scheme points to a discovery document instead of listing the flows and URLs.

```yaml
components:
  securitySchemes:
    oidc:
      type: openIdConnect
      openIdConnectUrl: https://auth.example.com/.well-known/openid-configuration
paths:
  /me:
    get:
      security:
        - oidc: [openid, profile, email]
```

### As a Scala model

One `SecurityScheme` is one named entry of `components.securitySchemes`. `SecuritySchemeKind` holds
the fields that each `type` uses, so a scheme can't carry another type's fields.
`OAuthFlow` does the same for each flow's URLs, and `OAuthFlows.of` rejects an empty set of flows.

```scala
import java.net.URI

/** A named entry of components.securitySchemes (OpenAPI 3.1.1 4.8.27, 3.2.0 4.27). The name is
  * the map's key: operations refer to schemes by it.
  */
final case class SecurityScheme(name: String, kind: SecuritySchemeKind, description: Option[String] = None,
    deprecated: Boolean = false) // deprecated: 3.2.0

/** The `type` field, with the fields each type uses. */
enum SecuritySchemeKind:
  case ApiKey(in: ApiKeyLocation, parameterName: String)
  case Http(scheme: HttpAuthScheme, bearerFormat: Option[String] = None)
  case MutualTls
  /** type: oauth2 */
  case OAuth2(flows: OAuthFlows, metadataUrl: Option[URI] = None) // metadataUrl: 3.2.0 oauth2MetadataUrl
  /** type: openIdConnect: the provider's discovery document */
  case OpenIdConnect(discoveryUrl: URI)

/** An apiKey's `in`. */
enum ApiKeyLocation:
  case Query, Header, Cookie

/** An http scheme's `scheme`: a name from the IANA HTTP Authentication Scheme Registry, compared
  * without regard to case. The registry can grow, and a spec may name an unregistered scheme:
  * Other keeps it.
  */
enum HttpAuthScheme(val wireName: String):
  case Basic        extends HttpAuthScheme("Basic")         // RFC 7617
  case Bearer       extends HttpAuthScheme("Bearer")        // RFC 6750
  case Concealed    extends HttpAuthScheme("Concealed")     // RFC 9729
  case Digest       extends HttpAuthScheme("Digest")        // RFC 7616
  case DPoP         extends HttpAuthScheme("DPoP")          // RFC 9449
  case GNAP         extends HttpAuthScheme("GNAP")          // RFC 9635
  case HOBA         extends HttpAuthScheme("HOBA")          // RFC 7486
  case Mutual       extends HttpAuthScheme("Mutual")        // RFC 8120
  case Negotiate    extends HttpAuthScheme("Negotiate")     // RFC 4559
  case OAuth        extends HttpAuthScheme("OAuth")         // RFC 5849 (OAuth 1.0)
  case PrivateToken extends HttpAuthScheme("PrivateToken")  // RFC 9577
  case ScramSha1    extends HttpAuthScheme("SCRAM-SHA-1")   // RFC 7804
  case ScramSha256  extends HttpAuthScheme("SCRAM-SHA-256") // RFC 7804
  case Vapid        extends HttpAuthScheme("vapid")         // RFC 8292
  case Other(name: String) extends HttpAuthScheme(name)

object HttpAuthScheme:
  private val registered = Seq(Basic, Bearer, Concealed, Digest, DPoP, GNAP, HOBA, Mutual, Negotiate,
    OAuth, PrivateToken, ScramSha1, ScramSha256, Vapid)
  def parse(name: String): HttpAuthScheme =
    registered.find(_.wireName.equalsIgnoreCase(name)).getOrElse(Other(name))

/** A scope's name and what it grants: the spec requires the map, which may be empty. */
type Scopes = Map[String, String]

/** One OAuth 2 flow (OpenAPI 3.1.1 4.8.29): each case has the URLs its flow requires, and only those. */
enum OAuthFlow:
  def refreshUrl: Option[URI]
  def scopes: Scopes

  /** RFC 6749 4.2. Deprecated by the OAuth 2.0 Security BCP (RFC 9700). */
  case Implicit(authorizationUrl: URI, refreshUrl: Option[URI], scopes: Scopes)
  /** RFC 6749 4.3. Deprecated by RFC 9700. */
  case Password(tokenUrl: URI, refreshUrl: Option[URI], scopes: Scopes)
  /** RFC 6749 4.4. */
  case ClientCredentials(tokenUrl: URI, refreshUrl: Option[URI], scopes: Scopes)
  /** RFC 6749 4.1. */
  case AuthorizationCode(authorizationUrl: URI, tokenUrl: URI, refreshUrl: Option[URI], scopes: Scopes)
  /** RFC 8628; OpenAPI 3.2.0. */
  case DeviceAuthorization(deviceAuthorizationUrl: URI, tokenUrl: URI, refreshUrl: Option[URI], scopes: Scopes)

/** The OAuth Flows Object: each flow at most once, by its field, and at least one. */
final case class OAuthFlows private (
    `implicit`: Option[OAuthFlow.Implicit],
    password: Option[OAuthFlow.Password],
    clientCredentials: Option[OAuthFlow.ClientCredentials],
    authorizationCode: Option[OAuthFlow.AuthorizationCode],
    deviceAuthorization: Option[OAuthFlow.DeviceAuthorization]
):
  /** The flows given, in the spec's order. */
  def all: List[OAuthFlow] =
    List(`implicit`, password, clientCredentials, authorizationCode, deviceAuthorization).flatten

object OAuthFlows:
  /** Left when no flow is given: the spec requires one. */
  def of(
      `implicit`: Option[OAuthFlow.Implicit] = None,
      password: Option[OAuthFlow.Password] = None,
      clientCredentials: Option[OAuthFlow.ClientCredentials] = None,
      authorizationCode: Option[OAuthFlow.AuthorizationCode] = None,
      deviceAuthorization: Option[OAuthFlow.DeviceAuthorization] = None
  ): Either[String, OAuthFlows] =
    val flows = new OAuthFlows(`implicit`, password, clientCredentials, authorizationCode, deviceAuthorization)
    if flows.all.isEmpty then Left("an oauth2 scheme needs at least one flow") else Right(flows)
```

## The pipeline

```text
┌────────────────────────────────────────────────────────────────┐
│ 1  swagger-parser reads the YAML into Java objects             │
│    (OpenAPI, Schema, Operation)                                │
└────────────────────────────────────────────────────────────────┘
                                 │
                                 ▼
┌────────────────────────────────────────────────────────────────┐
│ 2  DefaultCodegen turns them into template data                │
│    CodegenModel: classname, vars, required, dataType, ...      │
└────────────────────────────────────────────────────────────────┘
                                 │
                                 ▼
┌────────────────────────────────────────────────────────────────┐
│ 3  ScalaSttp4JsoniterClientCodegen adjusts that data (Java)    │
│    Scala types, unions, `Action.Status`, x-sttp-* flags        │
└────────────────────────────────────────────────────────────────┘
                                 │
                                 ▼
┌────────────────────────────────────────────────────────────────┐
│ 4  JMustache fills the templates: plain text                   │
│    model.mustache + data  ->  Action.scala                     │
└────────────────────────────────────────────────────────────────┘
                                 │
                                 ▼
┌────────────────────────────────────────────────────────────────┐
│    ----------- generator done; your build starts -----------   │
└────────────────────────────────────────────────────────────────┘
                                 │
                                 ▼
┌────────────────────────────────────────────────────────────────┐
│ 5  scalac compiles the client, and macros write the rest       │
│    jsoniter: JSON codecs   ParamEncoding: parameters           │
└────────────────────────────────────────────────────────────────┘
```

## Stage 1: the generator writes text

*Steps 1–4*

### 1. Parse

`swagger-parser` reads the YAML into Java objects. Inline schemas get names at this point.

### 2. Turn into template data

openapi-generator's shared code turns each schema into a `CodegenModel`, with a class name and a
list of fields (`vars`). Each field has a name, a type, and whether it is required. Operations become
`CodegenOperation`s in the same way.

### 3. Adjust for Scala

Our class, `ScalaSttp4JsoniterClientCodegen.java`, changes that data. Most of the generator's logic
lives here:

- maps types, for example `date-time` to `OffsetDateTime`
- turns `oneOf` into `A | B`
- sets enum types such as `Action.Status`
- adds the `x-sttp-*` flags that the templates read

### 4. Fill the templates

JMustache fills the `{{placeholders}}` in the `.mustache` files. For example,
`case class {{classname}}(` becomes `case class Action(`.

> [!IMPORTANT]
> This step is plain string writing. No Scala compiler is involved, so nothing here can check types.

## Stage 2: the Scala compiler writes the rest

*Step 5*

When you compile the client, two kinds of macros write code that the templates don't.

### JSON codecs (jsoniter's macro)

`JsonSupport.scala` contains lines like:

```scala
given actionCodec = deriveJsonCodec[Action]
```

jsoniter's `JsonCodecMaker.make` looks at the case class at compile time and writes a fast reader and
writer for it. The templates never write JSON code by hand.

### Parameters (our own macro)

This is `ParamEncoding`, and it is where `scala.quoted` is used:

1. It looks at a parameter's type and sorts it into a `Shape`: scalar, list, fields, map or union.
2. It checks that shape against where the parameter goes and its `style`. A nested object in a path,
   for example, is not allowed.
3. It reports every problem as a **compile error that names the field**.
4. Otherwise it writes the code that turns the value into query, header, path or cookie text.

## Why the work is split

| Who | Knows |
| --- | --- |
| **Generator** | The spec: names, wire values, styles, and required or nullable. |
| **Compiler** | The real types: aliases, unions, and custom types the user plugs in. |

So the templates only write the *shape* of the code: models, API methods, and calls such as:

```scala
ParamEncoding.query("status", status, FORM, true)
```

The macros then work out the exact encoding from the types, and turn mistakes into compile errors
instead of wrong requests at run time.

That is also why every change is checked twice:

| Check | What it tests |
| --- | --- |
| **Java tests** | The text the generator writes. |
| **Compiled samples** | What the macros write, including the strict check with `-Xcheck-macros`. |

## JSON as bytes

The generated client reads and writes JSON as bytes: `asJsonBody` parses responses directly from the
bytes, and `jsonBody` sends request bodies as bytes. sttp's `asJson` converts through a `String` each
way.

### Request bodies

In the generated code for `putThing` in the features sample, only the `.body(...)` line changes:

```scala
// before
      .contentType("application/json")
      .body(asJson(thing))

// now
      .contentType("application/json")
      .body(jsonBody(thing))
```

`asJson` is sttp's function (sttp-client4 jsoniter module):

```scala
def asJson[B](b: B)(implicit encoder: JsonValueCodec[B]): StringBody =
  StringBody(writeToString(b), Utf8, MediaType.ApplicationJson)
```

`jsonBody` is new, in the generated `Helpers.scala`:

```scala
def jsonBody[T: JsonValueCodec](value: T): sttp.client4.ByteArrayBody =
  sttp.client4.ByteArrayBody(writeToArray(value), sttp.model.MediaType.ApplicationJson)
```

What happens to `Thing(42, "café", Some("note"))`:

```text
before:  Thing ──writeToString──► String ──getBytes(UTF-8)──► bytes ──► socket
now:     Thing ──writeToArray───► bytes ──► socket
```

jsoniter writes bytes internally, even in `writeToString`. Before, it wrote bytes, converted them to
a `String`, and the backend converted the `String` back to bytes. Now the bytes it writes are the
bytes sent.

### Response bodies

In the generated code for `getThing`, only the `.response(...)` line changes:

```scala
// before
      .response(asJson[Thing])

// now
      .response(asJsonBody[Thing])
```

sttp's `asJson[B]`:

```scala
def asJson[B: JsonValueCodec: IsOption]: ResponseAs[Either[ResponseException[String], B]] =
  asString.mapWithMetadata(ResponseAs.deserializeRightWithError(deserializeJson[B])).showAsJson

def deserializeJson[B: JsonValueCodec: IsOption]: String => Either[JsonReaderException, B] = s =>
  try Right(readFromString[B](JsonInput.sanitize[B].apply(s)))   // empty body -> "null" for Option
  catch { case de: JsonReaderException => Left(de) }
```

The new `asJsonBody[T]` in `Helpers.scala`:

```scala
def asJsonBody[T: JsonValueCodec: IsOption]: ResponseAs[Either[ResponseException[String], T]] =
  asByteArrayAlways.mapWithMetadata { (bytes, meta) =>
    val charset = meta.contentType.flatMap(charsetOf).getOrElse("utf-8")
    def text    = new String(bytes, charset)                 // only built for errors
    if !meta.isSuccess then Left(UnexpectedStatusCode(text, meta))
    else
      val isOption = summon[IsOption[T]].isOption
      try
        if charset.equalsIgnoreCase("utf-8") || charset.equalsIgnoreCase("utf8") then
          Right(if isOption && isBlank(bytes) then readFromString[T]("null") else readFromArray[T](bytes))
        else
          val decoded = text                                    // e.g. charset=ISO-8859-1: as sttp did
          Right(readFromString[T](if isOption && decoded.trim.isEmpty then "null" else decoded))
      catch case e: JsonReaderException => Left(DeserializationException(text, e, meta))
  }.showAs("either(as string, as json)")
```

What happens to the body `{"id":7,"name":"café"}`:

```text
before:  socket ──► bytes ──new String(UTF-8)──► String ──readFromString──► Thing
now:     socket ──► bytes ──readFromArray──► Thing
```

`readFromString` encodes the `String` back into UTF-8 bytes before parsing. So before, the bytes were
copied twice for nothing.

`spec → generator → code → macro.`

```yaml
Ref:
  type: object
  required: [id]
  properties:
    id: { type: integer, format: int64 }
```
Generated by Java + templates:
```scala
// model/Ref.scala
case class Ref(
  @named("id") id: Long
)

// core/JsonSupport.scala
given refCodec: JsonValueCodec[Ref] = deriveJsonCodec
```
Fed into the macro:

the type Ref, with its one field id: Long
the annotation @named("id")
the fact that id has no default, so it is required
our settings (CodecMakerConfig)
What comes out (compiler output, cut down from about 120 lines):
```scala
given refCodec: JsonValueCodec[Ref] = new JsonValueCodec[Ref] {
  def nullValue: Ref = null

  def decodeValue(in: JsonReader, default: Ref): Ref =
    if in.isNextToken('{') then
      var _id: Long = 0L
      var p0: Int = 1                       // bit set: "id" not seen yet
      // ... loop over the keys ...
        in.readKeyAsCharBufOrNonEscapedAsciiMatch("id")
        // ... key "id" again        -> in.duplicatedKeyError("id")
        // ... key "id"              -> _id = in.readLong()
        // ... any other key         -> in.skip()
      if p0 != 0 then in.requiredFieldError("id")   // required: [id]
      new Ref(_id)
    else in.readNullOrTokenError(default, '{')

  def encodeValue(x: Ref, out: JsonWriter): Unit =
    out.writeObjectStart()
    out.writeNonEscapedAsciiKey("id")
    out.writeVal(x.id)
    out.writeObjectEnd()
}
```

```yaml
  /things/{id}:
    parameters:
      - name: id
        in: path
        required: true
        schema:
          type: integer
          format: int64
    get:
      tags: [features]
      operationId: getThing
      responses:
        '200':
          description: the thing
          content:
            application/json:
              schema:
                $ref: '#/components/schemas/Thing'
        '404':
          description: not found
          content:
            application/json:
              schema:
                $ref: '#/components/schemas/Error'
```
The spec gives no style or explode. For a path parameter, OpenAPI's defaults are style: simple and explode: false, and the generator writes those defaults out explicitly.

## 2. What Java + api.mustache generate

```scala
  /**
   * Available security schemes:
   *   apiKeyHeader (apiKey)
   *
   * @param id
   */
  def getThing(id: Long)(using Auth <:< org.openapitools.client.core.Authorization.ApiKey): sttp.client4.Request[Either[ResponseException[String], Thing]] =
    val idPathParam = ParamEncoding.path("id", id, PathStyleFormat.SIMPLE, false)
    val requestURL =
      ParamEncoding.url(baseUrl, "things", idPathParam)

    basicRequest
      .method(Method.GET, requestURL)
      .auth(authConfig, org.openapitools.client.core.ApiKeyLocation.HEADER, "X-API-Key")
      .response(asJson[Thing])
```      
