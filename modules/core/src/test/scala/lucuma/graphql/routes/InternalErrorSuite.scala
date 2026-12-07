// Copyright (c) 2016-2026 Association of Universities for Research in Astronomy, Inc. (AURA)
// For license information see LICENSE or https://opensource.org/licenses/BSD-3-Clause

package lucuma.graphql.routes

import cats.effect.IO
import cats.effect.testkit.TestControl
import cats.syntax.all.*
import clue.model.StreamingMessage.FromClient
import clue.model.StreamingMessage.FromServer
import clue.model.json.given
import fs2.Stream
import grackle.QueryCompiler.Elab
import grackle.QueryCompiler.SelectElaborator
import grackle.Result
import grackle.circe.CirceMapping
import grackle.syntax.*
import io.circe.Json
import io.circe.parser.decode
import munit.CatsEffectSuite
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.testing.TestingLogger
import org.typelevel.log4cats.testing.TestingLogger.ERROR
import org.typelevel.log4cats.testing.TestingLogger.LogMessage
import org.typelevel.otel4s.trace.Tracer

import scala.concurrent.duration.*
import scala.util.matching.Regex

// Mapping for InternalErrorSuite. Every field fails with an exception whose message holds an SQL
// statement, as a database error does. Each field fails in a different way:
//   internalResult - an internal error result
//   raises         - an exception raised in `F`
//   compileFails   - (query only) an internal error at compile time, before the operation runs
object InternalErrorMapping extends CirceMapping[IO]:

  val Secret: String = "SELECT c_secret FROM t_secret WHERE c_id = 'abc'"

  private def boom: Throwable = new RuntimeException(Secret)

  val schema = schema"""
    type Query {
      internalResult: String!
      raises: String!
      compileFails: String!
    }
    type Subscription {
      internalResult: String!
      raises: String!
    }
  """
  val QueryType        = schema.ref("Query")
  val SubscriptionType = schema.ref("Subscription")

  val typeMappings = TypeMappings.unchecked(
    ObjectMapping(QueryType)(
      CursorFieldJson("internalResult", _ => Result.internalError(boom), Nil),
      RootEffect.computeJson("raises")((_, _) => IO.raiseError(boom)),
      CursorFieldJson("compileFails", _ => Result.success(Json.fromString("unreachable")), Nil)
    ),
    ObjectMapping(SubscriptionType)(
      RootStream.computeJson("internalResult")((_, _) =>
        Stream(Result(Json.fromString("a")), Result.internalError[Json](boom)).covary[IO]
      ),
      RootStream.computeJson("raises")((_, _) =>
        Stream(Result(Json.fromString("a"))).covary[IO] ++ Stream.raiseError[IO](boom)
      )
    )
  )

  override val selectElaborator = SelectElaborator:
    case (QueryType, "compileFails", _) => Elab.internalError(boom)

object InternalErrorSuite:

  /** The message of an internal error, with the reference as its group. */
  val ClientMessage: Regex = """Internal error \(reference ([0-9a-f]{8})\)\.""".r

/**
 * An internal error on the web socket gives the client a generic message with a reference, never the
 * message of the exception. The log has the exception under the same reference.
 */
class InternalErrorSuite extends CatsEffectSuite:
  import InternalErrorMapping.Secret
  import InternalErrorSuite.ClientMessage

  given Tracer[IO] = Tracer.noop[IO]

  private val service: GraphQLService[IO] =
    TestService(InternalErrorMapping)

  private def subscribe(id: String, query: String): FromClient =
    decode[FromClient](s"""{"id":"$id","type":"subscribe","payload":{"query":"$query"}}""").fold(throw _, identity)

  // Runs the document as operation "1" on an initialized in-process connection, on the virtual
  // clock. Returns the replies and the messages that the connection logged.
  private def run(document: String): IO[(List[Reply], Vector[LogMessage])] =
    TestControl.executeEmbed:
      IO.delay(TestingLogger.impl[IO]()).flatMap: log =>
        given Logger[IO] = log
        BaseSuite
          .connectionResource(service)
          .use: (conn, queue) =>
            conn.receive(FromClient.ConnectionInit()) *>
              conn.receive(subscribe("1", document)) *>
              IO.sleep(1.second) *>
              queue.tryTakeN(none)
          .product(log.logged)

  // The client gets one error, with a reference and no trace of the exception. The log has the
  // exception under the same reference.
  private def assertReported(replies: List[Reply], logged: Vector[LogMessage]): Unit =
    val messages = replies.flatMap:
      case Reply.Send(FromServer.Error("1", es)) => es.toList.map(_.message)
      case _                                     => Nil
    messages match
      case List(ClientMessage(ref)) =>
        assert(!replies.toString.contains("c_secret"), s"The client got the exception message: $replies")
        val errors = logged.collect { case ERROR(m, t) => (m, t) }
        assert(
          errors.exists((m, t) => m.contains(ref) && t.exists(_.getMessage == Secret)),
          s"Expected an error with reference $ref and the exception in the log, got: $logged"
        )
      case other                    =>
        fail(s"Expected one internal error message, got $other from $replies")

  test("an internal error result of a query"):
    run("query { internalResult }").map(assertReported)

  test("an exception raised by a query"):
    run("query { raises }").map(assertReported)

  test("an internal error when the operation compiles"):
    run("query { compileFails }").map(assertReported)

  test("an internal error result of a subscription"):
    run("subscription { internalResult }").map(assertReported)

  test("an exception raised by a subscription"):
    run("subscription { raises }").map(assertReported)
