// Copyright (c) 2016-2026 Association of Universities for Research in Astronomy, Inc. (AURA)
// For license information see LICENSE or https://opensource.org/licenses/BSD-3-Clause

package lucuma.graphql.routes

import cats.effect.IO
import cats.effect.Resource
import cats.syntax.all.*
import grackle.Mapping
import grackle.QueryCompiler.IntrospectionLevel
import org.typelevel.otel4s.context.LocalProvider
import org.typelevel.otel4s.oteljava.context.Context
import org.typelevel.otel4s.oteljava.testkit.trace.TracesTestkit
import org.typelevel.otel4s.trace.Tracer

import scala.concurrent.duration.FiniteDuration

/** Service with no-op metrics and no mapping validation, for suites that do not test metrics. */
object TestService:
  def apply(
    mapping:        Mapping[IO],
    slowQueryAfter: Option[FiniteDuration] = GraphQLService.DefaultSlowQueryAfter.some
  )(using Tracer[IO]): GraphQLService[IO] =
    new GraphQLService[IO](mapping, slowQueryAfter, GraphQLMetrics.noop)

  def tracesTestkit: Resource[IO, TracesTestkit[IO]] =
    given LocalProvider[IO, Context] = LocalProvider.fromLiftIO[IO, Context]
    TracesTestkit.inMemory[IO]()

  /**
   * Compiles and runs a document in one request, as the web socket does. Subscriptions run to their
   * end.
   */
  def run(
    service:       GraphQLService[IO],
    document:      String,
    operationName: Option[String] = None
  ): IO[Unit] =
    service.request(RequestContext.empty, document, operationName): trace =>
      service
        .parse(trace, None, IntrospectionLevel.Full)
        .flatMap(_.toOption.traverse_(service.events(trace, _).compile.drain))
