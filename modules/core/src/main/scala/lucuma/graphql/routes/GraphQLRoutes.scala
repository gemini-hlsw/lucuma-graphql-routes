// Copyright (c) 2016-2026 Association of Universities for Research in Astronomy, Inc. (AURA)
// For license information see LICENSE or https://opensource.org/licenses/BSD-3-Clause

package lucuma.graphql.routes

import cats.effect.Async
import cats.syntax.all.*
import grackle.Mapping
import grackle.ValidationFailure.Severity
import org.http4s.HttpRoutes
import org.http4s.server.websocket.WebSocketBuilder2
import org.typelevel.log4cats.Logger
import org.typelevel.otel4s.metrics.Meter
import org.typelevel.otel4s.trace.Tracer

/**
 * The http4s routes of one Grackle mapping. Build one instance when the server starts.
 */
trait GraphQLRoutes[F[_]]:

  /**
   * The GraphQL endpoint, the web socket endpoint and the playground. Subscriptions need the web socket.
   */
  def routes(wsBuilder: WebSocketBuilder2[F]): HttpRoutes[F]

  /**
   * The GraphQL endpoint and the playground, with no web socket endpoint. Use it when the server
   * has no `WebSocketBuilder2`. Subscriptions are not available.
   */
  def httpRoutes: HttpRoutes[F]

object GraphQLRoutes:

  /**
   * Builds the routes of `mapping` and validates it. Raises `ValidationException` in `F` for a
   * failure of `severity` or greater.
   */
  def apply[F[_]: {Async, Logger, Tracer, Meter}](
    mapping:       Mapping[F],
    authenticator: Authenticator[F],
    config:        RoutesConfig = RoutesConfig.Default,
    severity:      Severity = Severity.Warning
  ): F[GraphQLRoutes[F]] =
    GraphQLService[F](mapping, severity).map(fromService(_, authenticator, config))

  /**
   * Builds the routes of `mapping` without validating it. Use it when you validate the mapping
   * yourself.
   */
  def unvalidated[F[_]: {Async, Logger, Tracer, Meter}](
    mapping:       Mapping[F],
    authenticator: Authenticator[F],
    config:        RoutesConfig = RoutesConfig.Default
  ): F[GraphQLRoutes[F]] =
    GraphQLService.unvalidated[F](mapping).map(fromService(_, authenticator, config))

  private[routes] def fromService[F[_]: {Async, Logger, Tracer}](
    service:       GraphQLService[F],
    authenticator: Authenticator[F],
    config:        RoutesConfig
  ): GraphQLRoutes[F] =
    val build = Routes.forService(service, authenticator, config)
    new GraphQLRoutes[F]:

      def routes(wsBuilder: WebSocketBuilder2[F]): HttpRoutes[F] =
        build(wsBuilder.some)

      lazy val httpRoutes: HttpRoutes[F] =
        build(none)
