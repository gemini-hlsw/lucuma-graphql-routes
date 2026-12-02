# lucuma-graphql-routes

This provides GraphQL routing via http (queries/mutations only), and via the Atom-based WebSocket protocol (all). This project will probably become a part of the [Clue](https://github.com/gemini-hlsw/clue) project, which provides a GraphQL client for the above protocols.

```scala
libraryDependencies += "edu.gemini" %% "lucuma-graphql-routes" % <version>
```

The `HttpRoutes` that this library builds run one `GraphQLService` for the life of the server. An `Authenticator` turns the credentials of a request into an `Auth` result. Build the service once, build the authenticator, and pass both to `Routes.forService`.

A `Tracer[F]` and a `Meter[F]` from [otel4s](https://typelevel.org/otel4s/) must be in scope to build the service. If you do not collect metrics, use `Meter.noop[F]`.

A service with no authentication:

```scala
for
  service <- GraphQLService[F](myMapping)
yield (wsb: WebSocketBuilder2[F]) => Routes.forOpenService(service, wsb)
```

A service that authenticates with a bearer token, and that lets an anonymous client read the schema:

```scala
val authenticator: Authenticator[F] =
  Authenticator.fromOptionF(_.flatTraverse(ssoClient.get).map(_.map(u => RequestContext(Env("user" -> u)))))

for
  service <- GraphQLService[F](myMapping)
  auth    <- authenticator.cached(5.minutes)
yield (wsb: WebSocketBuilder2[F]) => Routes.forService(service, auth, wsb)
```

If the client sends no token, the routes serve the schema and refuse every other request. Set `RoutesConfig.anonymous` to change this policy.

A mapping reads the user of the request out of the env:

```scala
override val selectElaborator = SelectElaborator:
  case (QueryType, "programs", Nil) =>
    Elab.envE[User]("user").flatMap(user => Elab.transformChild(filterForUser(user)))
```

Put the user in the env of the `RequestContext` that the authenticator returns. The routes pass that env to `compiler.compile` and to `interpreter.run`.

The resulting `HttpRoutes` will serve the following endpoints:

- `Root / "graphql"` using the [Serving over HTTP](https://http-spec.graphql.org/draft/) specification.
- `Root / "ws"` using the [GraphQL over WebSocket Protocol](https://github.com/enisdenjo/graphql-ws/blob/HEAD/PROTOCOL.md) specification.
- `Root / "playground.html"` serving the [GraphiQL](https://github.com/graphql/graphiql) HTML application.

The `"graphql"`, `"ws"`, and `"playground.html"` segments are defaults. To use different values, set the fields of `RoutesConfig`.

Two or three endpoints can have the same path. For example, `RoutesConfig(graphQLPath = "graphql", wsPath = "graphql", playgroundPath = "graphql")` serves all three endpoints at `/graphql`.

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

This library uses [otel4s](https://typelevel.org/otel4s/) for OpenTelemetry tracing. A `Tracer[F]` must be in scope when constructing routes. The spans follow the proposed GraphQL semantic conventions ([semantic-conventions#3515](https://github.com/open-telemetry/semantic-conventions/pull/3515)). The proposal is in development, so the spans can change with it.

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
- The full document goes in `graphql.document.full` only on an internal error, or when the operation runs for `slowQueryAfter` or longer.
- Grackle parsing, validation and variable coercing are in one validation span.
- Each GraphQL error is a `graphql.error` event, with at most 10 events per span. An event has `graphql.error.message`, and `graphql.document.locations`, `graphql.field.path` and `graphql.error.code` if the error has them. Errors caused by an exception also have `exception.type` and `exception.message`.
- A span with errors has status `Error`, `graphql.error.count` and `error.type`. The `error.type` is the `code` of the first error, else `GRAPHQL_PARSE_FAILED`, `GRAPHQL_VALIDATION_FAILED`, `GRAPHQL_EXECUTION_FAILED`, or the exception class name.
- Subscription event errors go on the event span. The event span has `graphql.subscription.id`, the client operation id.
- Errors that end a subscription also fail the root span. Raised exceptions go on the root span.
- An HTTP route rejection, for example a subscription over HTTP, is a root span error with `error.type` `GRAPHQL_OPERATION_NOT_SUPPORTED`.
- A web-socket operation with an active id is a root span error with `error.type` `GRAPHQL_OPERATION_ID_IN_USE`. The connection closes with code 4409.

## Metrics

The service records three metrics from the same proposal, with the attributes `graphql.operation.type` (once the document parses) and `error.type` (on error). The proposal makes `graphql.operation.name` opt-in, because clients can send any name. This library does not record it.

| Metric                                | Instrument               | Value                                                                                         |
| ------------------------------------- | ------------------------ | --------------------------------------------------------------------------------------------- |
| `graphql.server.request.duration`     | Histogram, `s`           | Duration of the root span. For subscriptions, until they end.                                 |
| `graphql.server.request.active`       | UpDownCounter, `{request}` | Compiled requests that have not ended. Has `graphql.operation.type` only.                   |
| `graphql.server.response.error_count` | Histogram, `{error}`     | Number of errors in a response. Subscriptions record one value per event.                     |

Duration buckets run from 5 ms to 1 hour, to fit subscriptions.

Trace context propagation differs by transport:

- **HTTP (queries/mutations)**: The standard `traceparent` HTTP header is propagated automatically by the http4s otel4s middleware in the calling application.
- **WebSocket subscriptions**: The WebSocket endpoint uses the [graphql-transport-ws](https://github.com/graphql/graphql-over-http/blob/main/rfcs/GraphQLOverWebSocket.md) protocol. If the client includes a W3C `traceparent` in the `extensions` field of the `subscribe` message, this library extracts it and re-parents the server span on the client's remote trace context, enabling end-to-end distributed tracing per subscription operation.
