// Copyright (c) 2016-2026 Association of Universities for Research in Astronomy, Inc. (AURA)
// For license information see LICENSE or https://opensource.org/licenses/BSD-3-Clause

package lucuma.graphql.routes

import cats.data.Ior
import cats.data.NonEmptyChain
import cats.data.NonEmptyList
import cats.syntax.all.*
import clue.model.*
import clue.model.GraphQLError
import clue.model.StreamingMessage.FromServer
import grackle.Problem
import grackle.Result
import grackle.Result.*
import io.circe.Json
import org.typelevel.otel4s.trace.Tracer

// Extract W3C trace context headers (traceparent, tracestate) from the GraphQL
// `extensions` object so otel4s can re-parent spans on the client.
extension (extensions: Option[GraphQLExtensions])

  private[routes] def traceCarrier: Map[String, String] =
    extensions.fold(Map.empty):
      _.toMap.flatMap((k, v) => v.asString.filter(_.nonEmpty).map(k -> _))

// Only join a remote context when the client sent one. Otherwise keep the current span context.
private[routes] def joinRemote[F[_]: {Tracer as T}, A](extensions: Option[GraphQLExtensions])(fa: F[A]): F[A] =
  val carrier = extensions.traceCarrier
  if carrier.contains("traceparent") then T.joinOrRoot(carrier)(fa) else fa

private[routes] def mkGraphqlError(p: Problem): GraphQLError =
  GraphQLError(
    p.message,
    NonEmptyList.fromList(p.path.map({
      case Problem.PathSegment.Name(n)  => GraphQLError.PathElement.string(n)
      case Problem.PathSegment.Index(i) => GraphQLError.PathElement.int(i)
    })),
    NonEmptyList.fromList(p.locations.map(GraphQLError.Location(_, _))),
    p.extensions
  )

private[routes] def mkGraphqlErrors(problems: NonEmptyChain[Problem]): GraphQLErrors =
  problems.toNonEmptyList.map(mkGraphqlError)

private[routes] def mkGraphqlErrors(error: Throwable): GraphQLErrors =
  NonEmptyList.one(mkGraphqlError(Problem(s"Internal Error: ${error.getMessage}")))

private[routes] def mkFromServer(r: Result[Json], id: String): Either[FromServer.Error, FromServer.Next] =
  r match {
    case Success(json)      => FromServer.Next(id, GraphQLResponse(json.rightIor)).asRight
    case Warning(ps, json)  => FromServer.Next(id, GraphQLResponse(Ior.both(mkGraphqlErrors(ps), json))).asRight
    case Failure(ps)        => FromServer.Error(id, mkGraphqlErrors(ps)).asLeft
    case InternalError(err) => FromServer.Error(id, mkGraphqlErrors(err)).asLeft
  }
