> [!IMPORTANT]
> This library has been upstreamed into the [grackle](https://typelevel.org/grackle/) `grackle-http4s` module

# lucuma-graphql-routes

This provides GraphQL routing via http (queries/mutations only), and via the Atom-based WebSocket protocol (all). This project will probably become a part of the [Clue](https://github.com/gemini-hlsw/clue) project, which provides a GraphQL client for the above protocols.

```scala
libraryDependencies += "edu.gemini" %% "lucuma-graphql-routes" % <version>
```

`GraphQLRoutes` builds the http4s routes of one Grackle `Mapping`. It takes three arguments:

- the `Mapping`
- an `Authenticator`, which turns the credentials of a client into an `Auth` result
- a `RoutesConfig` configuration case class.

Build one `GraphQLRoutes` when the server starts. The `Logger[F]`, `Tracer[F]` and `Meter[F]` must be in scope. The `Logger[F]` comes from [log4cats](https://typelevel.org/log4cats/). The `Tracer[F]` and `Meter[F]` come from [otel4s](https://typelevel.org/otel4s/). If you do not collect traces or metrics, use `Tracer.noop[F]` and `Meter.noop[F]`.

Routes with no authentication:

```scala
for
  graphQL <- GraphQLRoutes(myMapping, Authenticator.open).toResource
  server  <- EmberServerBuilder
               .default[IO]
               .withHttpWebSocketApp(wsb => graphQL.routes(wsb).orNotFound)
               .build
yield server
```

`GraphQLRoutes` gives two sets of routes:

- `routes(wsBuilder)` has the GraphQL endpoint, the web socket endpoint and the playground.
- `httpRoutes` has the GraphQL endpoint and the playground. Use it when the server has no `WebSocketBuilder2`. Subscriptions are not available.

`GraphQLRoutes.apply` validates the mapping and raises `ValidationException` in `F` if it is not valid. `GraphQLRoutes.unvalidated` skips the validation.

Routes that authenticate with a bearer token. An anonymous client can still read the schema:

```scala
val authenticator: Authenticator[F] =
  Authenticator.authorization:
    _.flatTraverse(ssoClient.get).map(user => Auth.fromOption(user.map(u => RequestContext(Env("user" -> u)))))

GraphQLRoutes(myMapping, authenticator)
```

If the client sends no token, the routes serve the schema and refuse every other request. Set `RoutesConfig.anonymous` to change this policy.

To serve two mappings from one server, give each one its own path. `RoutesConfig.singlePath` puts all three endpoints at one path:

```scala
for
  starWars <- GraphQLRoutes(starWarsMapping, Authenticator.open, RoutesConfig.singlePath("starwars"))
  world    <- GraphQLRoutes(worldMapping, Authenticator.open, RoutesConfig.singlePath("world"))
yield starWars.httpRoutes <+> world.httpRoutes
```

### Authentication

An `Authenticator` has one method:

```scala
def authenticate(credentials: Credentials[F]): F[Auth]
```

`Credentials` has two cases:

- `Credentials.Http(request)` is the HTTP request of a query or a mutation. Read headers or cookies, not the body. The routes read the body after authentication.
- `Credentials.WebSocket(payload)` is the payload of the `connection_init` message of a web socket, or `None` if it has none.

`credentials.authorization` gives the raw `Authorization` value of either case, as an `Option[String]`.

The `Authenticator` object has two helpers:

- `Authenticator.authorization(f)` parses `credentials.authorization`, and gives `f` the result as an `Option[Authorization]`. A value that does not parse gives `Auth.Denied`, and `f` does not run.
- `Authenticator.open` accepts every client.

Write your own function for other cases. This example reads an API key:

```scala
val authenticator: Authenticator[F] =
  Authenticator: credentials =>
    val key = credentials match
      case Credentials.WebSocket(payload) => payload.flatMap(_("apiKey")).flatMap(_.asString)
      case Credentials.Http(request)      => request.headers.get(ci"X-Api-Key").map(_.head.value)
    key.fold(Auth.Anonymous.pure[F])(lookupApiKey)
```

`AuthCache.cached` puts a cache in front of an authenticator. You supply the function that gives the cache key. For an authenticator from `Authenticator.authorization`, the key is `_.authorization`:

```scala
for
  cached  <- AuthCache.cached(Authenticator.authorization(ssoLookup), AuthCacheConfig(5.minutes))(_.authorization)
  graphQL <- GraphQLRoutes(myMapping, cached).toResource
yield graphQL
```

Clients with the same key get the same result, so the key must cover every credential value that your authenticator reads. The cache keeps each result for `ttl`. Failures are never cached. `Auth.Denied` results are cached only if `cacheDenials` is set. The result is a `Resource`.

A mapping reads the user of the request out of the env:

```scala
override val selectElaborator = SelectElaborator:
  case (QueryType, "programs", Nil) =>
    Elab.envE[User]("user").flatMap(user => Elab.transformChild(filterForUser(user)))
```

Put the user in the env of the `RequestContext` that the authenticator returns. The routes pass that env to `compiler.compile` and to `interpreter.run`.

### Endpoints

The routes serve the following endpoints:

- `Root / "graphql"` using the [Serving over HTTP](https://http-spec.graphql.org/draft/) specification.
- `Root / "ws"` using the [GraphQL over WebSocket Protocol](https://github.com/enisdenjo/graphql-ws/blob/HEAD/PROTOCOL.md) specification.
- `Root / "playground.html"` serving the [GraphiQL](https://github.com/graphql/graphiql) HTML application.

The `"graphql"`, `"ws"`, and `"playground.html"` segments are defaults. To use different values, set the fields of `RoutesConfig`.

Two or three endpoints can share a path. For example, `RoutesConfig.singlePath("graphql")` serves all three endpoints at `/graphql`.

### Internal errors

An internal error is a `Result.InternalError`, or an exception that the mapping raises. The client never gets the message of its exception, because that message can hold internal details such as an SQL statement and its bound values. The client gets `Internal error (reference 3f9c2a1b).` instead. The log gets the exception at level `ERROR`, under the same reference. If logging fails, the client gets `Internal error.` with no reference, and still gets its reply. Over HTTP, the status is 500. Over a web socket, the message is a terminal `error` message for the operation.

## Migration from 0.18

`GraphQLRoutes` is now the one entry point. `RoutesConfig` is the one configuration object.
An `Authenticator` gets the full `Credentials` of the client.

| 0.18                                                              | 0.19                                                                        |
| ----------------------------------------------------------------- | --------------------------------------------------------------------------- |
| `GraphQLService[F](mapping)`                                      | `GraphQLRoutes(mapping, authenticator, config)`                             |
| `GraphQLService.unvalidated[F](mapping)`                          | `GraphQLRoutes.unvalidated(mapping, authenticator, config)`                 |
| `Routes.forService(service, authenticator, wsb, config)`          | `graphQLRoutes.routes(wsb)`                                                 |
| `Routes.forOpenService(service, wsb, config)`                     | `GraphQLRoutes(mapping, Authenticator.open, config)`, then `.routes(wsb)`   |
| Routes for a server with no web socket                            | `graphQLRoutes.httpRoutes`                                                  |
| The same value for the three paths of `RoutesConfig`              | `RoutesConfig.singlePath(path)`                                             |
| `WsRouteHandler.DefaultKeepAlive`                                 | `RoutesConfig.DefaultKeepAlive`                                             |
| The `slowQueryAfter` parameter of `GraphQLService`                | `RoutesConfig.slowQueryAfter`                                               |
| `GraphQLService.DefaultSlowQueryAfter`                            | `RoutesConfig.DefaultSlowQueryAfter`                                        |
| `Authenticator(f)` with `f: Option[Authorization] => F[Auth]`     | `Authenticator.authorization(f)`                                            |
| `Authenticator.fromOptionF(f)`                                    | `Authenticator.authorization(h => f(h).map(Auth.fromOption))`               |
| `authenticator.cached(ttl)`, in `F`                               | `AuthCache.cached(authenticator, AuthCacheConfig(ttl))(_.authorization)`    |
| `authenticator.cachedWith(cache)` and the `AuthCache` trait       | removed                                                                     |

A malformed `Authorization` header now gives status 403. In 0.18, the client continued with no
credentials.

The public API is `GraphQLRoutes`, `RoutesConfig`, `AnonymousPolicy`, `Authenticator`,
`Credentials`, `Auth`, `RequestContext`, `AuthCache` and `AuthCacheConfig`. All other types are private, for example `GraphQLService` and `Routes`.

## Migration from 0.15

`Routes.forService` no longer takes a function that builds a `GraphQLService` for each request. It
takes one service, which you build once, and an `Authenticator`.

| 0.15                                                                  | 0.16                                                                                       |
| --------------------------------------------------------------------- | ------------------------------------------------------------------------------------------ |
| `service: Option[Authorization] => F[Option[GraphQLService[F]]]`      | `service: GraphQLService[F]` and `authenticator: Authenticator[F]`                         |
| `GraphQLService(mapping, props*)`                                     | `GraphQLService[F](mapping)`, which gives `F[GraphQLService[F]]` and validates the mapping |
| A `None` result, which gave status 403                                | `Auth.Denied(message)`, or `Auth.Anonymous` with `AnonymousPolicy.Deny`                    |
| Your own introspection-only mapping for a client with no credentials  | `AnonymousPolicy.IntrospectionOnly`, which is the default                                  |
| The `props` parameter of `GraphQLService`                             | `RequestContext.attributes`                                                                |
| `graphQLPath`, `wsPath`, `playgroundPath`, and `keepAlive` parameters | the fields of `RoutesConfig`                                                               |

A mapping that took the user as a constructor parameter now reads it from the env that the routes
pass to `compile` and to `interpreter.run`. Put the user in the env of the `RequestContext` that
your authenticator returns.

## Tracing

This library uses [otel4s](https://typelevel.org/otel4s/) for OpenTelemetry tracing. A `Tracer[F]` must be in scope when you build a `GraphQLRoutes`. The spans follow the proposed GraphQL semantic conventions ([semantic-conventions#3515](https://github.com/open-telemetry/semantic-conventions/pull/3515)). The proposal is still in development, so the spans can change.

Each operation produces this span tree:

```
query | mutation | subscription      graphql.processing.type = request
├── GraphQL Document Validation      graphql.processing.type = validate
├── GraphQL Operation Execution      graphql.processing.type = execute (queries and mutations)
└── GraphQL Subscription Event       graphql.processing.type = subscription_event (one per result)
```

- The root span starts as `GraphQL Operation`, and takes the operation type as name once the document parses. A document that parses but fails validation still gives the type of the operation that it selects. Over a web socket, the root span lasts as long as the subscription.
- Over HTTP, the root span has kind `Internal`, because the HTTP server span is the server span. Over a web socket, no HTTP server span encloses the operation, so the root span has kind `Server`. The proposal gives `Internal` for all transports. The merged GraphQL conventions give `Server`.
- The root span has `graphql.operation.type`, `graphql.operation.name` (if not empty), `graphql.document.hash` (`sha256:<hex>`), and the `RequestContext` attributes. Over a web socket, it also has `connection.fromclient.id`.
- The full document goes in `graphql.document.full` only on an internal error, or when the operation runs for `RoutesConfig.slowQueryAfter` or longer.
- Grackle parsing, validation and variable coercing are in one validation span.
- Each GraphQL error is a `graphql.error` event, with at most 10 events per span. An event has `graphql.error.message`, and `graphql.document.locations`, `graphql.field.path` and `graphql.error.code` if the error has them. Errors caused by an exception also have `exception.type` and `exception.message`.
- A span with errors has status `Error`, `graphql.error.count` and `error.type`. The `error.type` is the `code` of the first error, else `GRAPHQL_PARSE_FAILED`, `GRAPHQL_VALIDATION_FAILED`, `GRAPHQL_EXECUTION_FAILED`, or the exception class name.
- Subscription event errors go on the event span. The event span has `graphql.subscription.id`, the client operation id.
- Errors that end a subscription also fail the root span. Raised exceptions go on the root span.
- An HTTP route rejection, for example a subscription over HTTP, is a root span error with `error.type` `GRAPHQL_OPERATION_NOT_SUPPORTED`.
- A web-socket operation with an active id is a root span error with `error.type` `GRAPHQL_OPERATION_ID_IN_USE`. The connection closes with code 4409.

## Metrics

The routes record three metrics from the same proposal. Their attributes are `graphql.operation.type` (once the document parses) and `error.type` (on error). The proposal makes `graphql.operation.name` opt-in, because clients can send any name. This library does not record it.

| Metric                                | Instrument               | Value                                                                                         |
| ------------------------------------- | ------------------------ | --------------------------------------------------------------------------------------------- |
| `graphql.server.request.duration`     | Histogram, `s`           | Duration of the root span. For subscriptions, until they end.                                 |
| `graphql.server.request.active`       | UpDownCounter, `{request}` | Compiled requests that have not ended. Has `graphql.operation.type` only.                   |
| `graphql.server.response.error_count` | Histogram, `{error}`     | Number of errors in a response. Subscriptions record one value per event.                     |

Duration buckets run from 5 ms to 1 hour, to fit subscriptions.

Trace context propagation differs by transport:

- **HTTP (queries/mutations)**: The standard `traceparent` HTTP header is propagated automatically by the http4s otel4s middleware in the calling application.
- **WebSocket subscriptions**: The WebSocket endpoint uses the [graphql-transport-ws](https://github.com/graphql/graphql-over-http/blob/main/rfcs/GraphQLOverWebSocket.md) protocol. If the client includes a W3C `traceparent` in the `extensions` field of the `subscribe` message, this library extracts it and re-parents the server span on the client's remote trace context, enabling end-to-end distributed tracing per subscription operation.
