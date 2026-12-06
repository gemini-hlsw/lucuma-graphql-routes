// Copyright (c) 2016-2026 Association of Universities for Research in Astronomy, Inc. (AURA)
// For license information see LICENSE or https://opensource.org/licenses/BSD-3-Clause

package lucuma.graphql.routes

import cats.effect.IO
import cats.syntax.all.*
import grackle.Env
import grackle.ValidationException
import grackle.circe.CirceMapping
import grackle.syntax.*
import io.circe.Json
import io.circe.literal.*
import munit.CatsEffectSuite
import org.http4s.Header
import org.http4s.HttpApp
import org.http4s.Method
import org.http4s.Request
import org.http4s.Status
import org.http4s.circe.*
import org.http4s.headers.Authorization
import org.http4s.implicits.*
import org.http4s.server.websocket.WebSocketBuilder2
import org.typelevel.log4cats.Logger
import org.typelevel.otel4s.metrics.Meter
import org.typelevel.otel4s.trace.Tracer

object BrokenMapping extends CirceMapping[IO]:
  val schema       = schema"""type Query { foo: Int, bar: Int }"""
  val QueryType    = schema.ref("Query")
  val typeMappings = TypeMappings.unchecked(ObjectMapping(QueryType, Nil))

class GraphQLRoutesSuite extends CatsEffectSuite:

  given Logger[IO] = BaseSuite.logger
  given Tracer[IO] = Tracer.noop[IO]
  given Meter[IO]  = Meter.noop[IO]

  private val openRoutes = GraphQLRoutes(TestMapping, Authenticator.open)

  private val echo = json"""{"query": "query { echo(s: \"hi\") }"}"""

  private def post(app: HttpApp[IO], path: String): IO[(Status, Json)] =
    app
      .run(Request[IO](Method.POST, uri"/".addPath(path)).withEntity(echo))
      .flatMap(response => response.as[Json].tupleLeft(response.status))

  private def get(app: HttpApp[IO], path: String, headers: (String, String)*): IO[(Status, String)] =
    app
      .run(Request[IO](Method.GET, uri"/".addPath(path)).putHeaders(headers.map(Header.ToRaw.keyValuesToRaw)*))
      .flatMap(response => response.bodyText.compile.string.tupleLeft(response.status))

  private val upgrade = List("Connection" -> "Upgrade", "Upgrade" -> "websocket", "Sec-WebSocket-Key" -> "dGhlIHNhbXBsZSBub25jZQ==", "Sec-WebSocket-Version" -> "13")

  test("GraphQLRoutes.apply raises for a mapping that does not validate."):
    GraphQLRoutes(BrokenMapping, Authenticator.open).intercept[ValidationException]

  test("GraphQLRoutes.unvalidated accepts a mapping that does not validate."):
    GraphQLRoutes.unvalidated(BrokenMapping, Authenticator.open).void

  test("httpRoutes answers a query."):
    openRoutes.flatMap: graphQL =>
      post(graphQL.httpRoutes.orNotFound, "graphql").map: (status, body) =>
        assertEquals(status, Status.Ok)
        assertEquals(body, json"""{"data": {"echo": "hi"}}""")

  test("httpRoutes has no web socket endpoint."):
    openRoutes.flatMap: graphQL =>
      get(graphQL.httpRoutes.orNotFound, "ws", upgrade*).map: (status, _) =>
        assertEquals(status, Status.NotFound)

  test("The playground of httpRoutes has no subscription client."):
    openRoutes.flatMap: graphQL =>
      get(graphQL.httpRoutes.orNotFound, "playground.html").map: (status, page) =>
        assertEquals(status, Status.Ok)
        assert(page.contains("url: '/graphql'"), page)
        assert(!page.contains("subscriptionClient"), page)

  test("routes has the web socket endpoint, and its playground has a subscription client."):
    (openRoutes, WebSocketBuilder2[IO]).flatMapN: (graphQL, wsb) =>
      val app = graphQL.routes(wsb).orNotFound
      for
        (wsStatus, _)    <- get(app, "ws", upgrade*)
        (status, page)   <- get(app, "playground.html")
        (postStatus, _)  <- post(app, "graphql")
      yield
        assertEquals(wsStatus, Status.NotImplemented)
        assertEquals(status, Status.Ok)
        assert(page.contains("subscriptionClient: createClient({ url: '/ws' })"), page)
        assertEquals(postStatus, Status.Ok)

  test("The routes use the authenticator and the config."):
    val authenticator = Authenticator.authorization[IO]:
      case Some(Authorization(_)) => Auth(Env("user" -> "bob")).pure[IO]
      case None                   => Auth.Anonymous.pure[IO]
    GraphQLRoutes(TestMapping, authenticator, RoutesConfig.singlePath("api/test").copy(anonymous = AnonymousPolicy.Deny)).flatMap: graphQL =>
      post(graphQL.httpRoutes.orNotFound, "api/test").map: (status, _) =>
        assertEquals(status, Status.Forbidden)
