// Copyright (c) 2016-2026 Association of Universities for Research in Astronomy, Inc. (AURA)
// For license information see LICENSE or https://opensource.org/licenses/BSD-3-Clause

package lucuma.graphql.routes

import cats.Eval
import cats.data.NonEmptyChain
import cats.effect.Resource
import cats.effect.Temporal
import cats.syntax.all.*
import fs2.Stream
import grackle.Ast
import grackle.Mapping
import grackle.Operation
import grackle.Problem
import grackle.QueryCompiler.IntrospectionLevel
import grackle.Result
import grackle.ValidationFailure.Severity
import io.circe.Json
import io.circe.JsonObject
import org.typelevel.otel4s.AttributeKey
import org.typelevel.otel4s.metrics.Meter
import org.typelevel.otel4s.semconv.experimental.attributes.GraphqlExperimentalAttributes.*
import org.typelevel.otel4s.trace.SpanKind
import org.typelevel.otel4s.trace.Tracer

import scala.concurrent.duration.*

/**
 * Runs GraphQL operations against `mapping` under otel4s spans, and records otel4s metrics. Both
 * follow the GraphQL semantic conventions of semantic-conventions#3515, see `OperationTrace`.
 *
 * @param slowQueryAfter
 *   when a query or mutation takes this long or longer, its root span gets the full document
 *   under `FullDocumentKey`, so slow operations can be reproduced. The time covers execution
 *   only, not compilation. Subscriptions are never timed. `None` turns this off. Internal errors
 *   record the full document either way.
 */
final class GraphQLService[F[_]: {Temporal as F, Tracer}] private[routes] (
  val mapping:        Mapping[F],
  val slowQueryAfter: Option[FiniteDuration],
  metrics:            GraphQLMetrics[F]
) {

  /** Service for `other`, sharing the metric instruments. */
  private[routes] def withMapping(other: Mapping[F]): GraphQLService[F] =
    new GraphQLService(other, slowQueryAfter, metrics)

  def isSubscription(op: Operation): Boolean =
    mapping.schema.subscriptionType.exists(_ =:= op.rootTpe)

  def isMutation(op: Operation): Boolean =
    mapping.schema.mutationType.exists(_ =:= op.rootTpe)

  /** The `graphql.operation.type` of an operation. */
  def operationType(op: Operation): GraphqlOperationTypeValue =
    if isSubscription(op)  then GraphqlOperationTypeValue.Subscription
    else if isMutation(op) then GraphqlOperationTypeValue.Mutation
    else                   GraphqlOperationTypeValue.Query

  private def compile(
    ctx:   RequestContext,
    query: String,
    op:    Option[String],
    vars:  Option[JsonObject],
    level: IntrospectionLevel
  ): F[Result[Operation]] =
    F.unit.map: _ =>
      mapping.compiler.compile(
        query,
        op,
        vars.map(_.toJson),
        introspectionLevel = level,
        reportUnused       = false,
        env                = ctx.env
      )

  /**
   * Compiles a document under a `GraphQL Document Validation` span. `ctx.env` reaches every
   * elaborator, and `level` gates introspection. Grackle parses, validates and coerces variables
   * in one step, so one span covers all three.
   */
  def parse(
    ctx:   RequestContext,
    query: String,
    op:    Option[String],
    vars:  Option[JsonObject],
    level: IntrospectionLevel = IntrospectionLevel.Full
  ): F[Result[Operation]] =
    OperationTrace
      .validationSpan(OperationTrace.hashAttribute(query), compileErrorType(Eval.later(parses(query)), _))(
        compile(ctx, query, op, vars, level)
      )
      .map(_._1)

  /**
   * True if the GraphQL document parses. The HTTP routes use this to tell a syntax error, which
   * gives status 400, from a validation error, which gives status 422.
   */
  def parses(document: String): Boolean =
    parseDocument(document).isDefined

  private def parseDocument(document: String): Option[Ast.Document] =
    mapping.graphQLParser.parseText(document).toOption

  /**
   * The `error.type` of a compile failure: the `code` of the first error, else a parse or
   * validation failure. Evaluates `documentParses` only in the else case.
   */
  private def compileErrorType(documentParses: Eval[Boolean], problems: List[Problem]): String =
    problems.headOption
      .flatMap(OperationTrace.errorCode)
      .getOrElse(if documentParses.value then OperationTrace.ValidationFailed else OperationTrace.ParseFailed)

  /**
   * Starts the root span of a request. The caller must call `OperationTrace.end`.
   * `clientOperationId` is the id from a web-socket client. Over HTTP, the root span is `Internal`,
   * because the span of the HTTP server is the server span.
   */
  private[routes] def startRequest(
    ctx:               RequestContext,
    document:          String,
    operationName:     Option[String],
    clientOperationId: Option[String] = None,
    kind:              SpanKind = SpanKind.Internal
  ): F[OperationTrace[F]] =
    OperationTrace.start(metrics, ctx, document, operationName, clientOperationId, parseDocument, kind)

  /** Runs `use` in a new request, and ends the request after `use`. */
  private[routes] def request[A](
    ctx:           RequestContext,
    document:      String,
    operationName: Option[String]
  )(use: OperationTrace[F] => F[A]): F[A] =
    Resource.make(startRequest(ctx, document, operationName))(_.end).use(use)

  private[routes] def parse(trace: OperationTrace[F], vars: Option[JsonObject], level: IntrospectionLevel): F[Result[Operation]] =
    trace.validation(operationType, compileErrorType(trace.documentParses, _))(
      compile(trace.ctx, trace.document, trace.operationName, vars, level)
    )

  /** Runs a query or mutation. */
  private[routes] def query(trace: OperationTrace[F], op: Operation): F[Result[Json]] =
    trace.execution(operationType(op), slowQueryAfter)(runQuery(trace.ctx, op))

  private[routes] def subscribe(trace: OperationTrace[F], op: Operation): Stream[F, Result[Json]] =
    trace.subscription(operationType(op))(runInterpreter(trace.ctx, op))

  /**
   * Results of an operation over a web socket. A query or mutation gives one element. The stream
   * does not end the trace. The caller must, also on cancellation before the stream starts.
   */
  private[routes] def events(trace: OperationTrace[F], op: Operation): Stream[F, Result[Json]] =
    if isSubscription(op) then subscribe(trace, op) else Stream.eval(query(trace, op))

  private def runQuery(ctx: RequestContext, op: Operation): F[Result[Json]] =
    runInterpreter(ctx, op).compile.toList
      .map {
        case List(e) => e
        case other   =>
          Result.internalError(
            GrackleException(Problem(s"Expected exactly one result, found ${other.length}."))
          )
      }

  private def runInterpreter(ctx: RequestContext, op: Operation): Stream[F, Result[Json]] =
    mapping.interpreter.run(op.query, op.rootTpe, ctx.env)

}

object GraphQLService {

  /**
   * The full document of an operation that ended in an internal error, or of a query that ran
   * for `slowQueryAfter` or longer, capped at 64K characters.
   */
  val FullDocumentKey: AttributeKey[String] = AttributeKey("graphql.document.full")

  /** The default `slowQueryAfter`: queries at or over two seconds record their full document. */
  val DefaultSlowQueryAfter: FiniteDuration = 2.seconds

  /**
   * Builds a service and validates its mapping. It raises `ValidationException` in F when the
   * mapping has a failure of `severity` or greater. Metric instruments come from `Meter[F]`.
   */
  def apply[F[_]: {Temporal as F, Tracer, Meter}](
    mapping:        Mapping[F],
    severity:       Severity = Severity.Warning,
    slowQueryAfter: Option[FiniteDuration] = DefaultSlowQueryAfter.some
  ): F[GraphQLService[F]] =
    mapping.validateInto[F](severity) *>
      F.catchNonFatal(mapping.compiler) *>
      unvalidated(mapping, slowQueryAfter)

  /**
   * Builds a service and does not validate its mapping. Use it when the caller already validated
   * the mapping on its own terms. Metric instruments come from `Meter[F]`.
   */
  def unvalidated[F[_]: {Temporal, Tracer, Meter}](
    mapping:        Mapping[F],
    slowQueryAfter: Option[FiniteDuration] = DefaultSlowQueryAfter.some
  ): F[GraphQLService[F]] =
    GraphQLMetrics[F].map(new GraphQLService[F](mapping, slowQueryAfter, _))

}

case class GrackleException(problems: List[Problem]) extends Exception
object GrackleException {
  def apply(problems: NonEmptyChain[Problem]): GrackleException = apply(problems.toList)
  def apply(problem: Problem): GrackleException = apply(List(problem))
}
