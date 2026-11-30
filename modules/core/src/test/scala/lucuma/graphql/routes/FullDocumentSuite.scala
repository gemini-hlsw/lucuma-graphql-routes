// Copyright (c) 2016-2026 Association of Universities for Research in Astronomy, Inc. (AURA)
// For license information see LICENSE or https://opensource.org/licenses/BSD-3-Clause

package lucuma.graphql.routes

import cats.effect.IO
import cats.effect.testkit.TestControl
import cats.syntax.option.*
import fs2.Stream
import grackle.Result
import grackle.circe.CirceMapping
import grackle.syntax.*
import io.circe.Json
import io.opentelemetry.api.common.AttributeKey as JAttributeKey
import io.opentelemetry.sdk.trace.data.SpanData
import munit.CatsEffectSuite
import org.typelevel.otel4s.trace.Tracer

import scala.concurrent.duration.*

// Fields that end four ways: fine, slowly, with an internal error result, and with a thrown exception.
object OutcomeMapping extends CirceMapping[IO]:
  val schema           = schema"""
    type Query { ok: String!, slow: String!, broken: String!, throws: String! }
    type Subscription { broken: String!, throws: String! }
  """
  val QueryType        = schema.ref("Query")
  val SubscriptionType = schema.ref("Subscription")

  /** The time `slow` takes. On the virtual clock, its execution takes exactly this long. */
  val SlowTime: FiniteDuration = 50.millis

  val typeMappings     = TypeMappings.unchecked(
    ObjectMapping(
      QueryType,
      List(
        RootEffect.computeJson("ok")((_, _) => IO.pure(Result(Json.fromString("ok")))),
        RootEffect.computeJson("slow")((_, _) =>
          IO.sleep(SlowTime).as(Result(Json.fromString("ok")))
        ),
        RootEffect.computeJson("broken")((_, _) => IO.pure(Result.internalError("boom"))),
        RootEffect.computeJson("throws")((_, _) => IO.raiseError(new RuntimeException("boom")))
      )
    ),
    ObjectMapping(
      SubscriptionType,
      List(
        RootStream.computeJson("broken")((_, _) => Stream.emit(Result.internalError("boom"))),
        RootStream.computeJson("throws")((_, _) => Stream.raiseError(new RuntimeException("boom")))
      )
    )
  )

class FullDocumentSuite extends CatsEffectSuite:

  private val FullDocument = JAttributeKey.stringKey(GraphQLService.FullDocumentKey.name)
  private val Hash         = JAttributeKey.stringKey("graphql.document.hash")
  private val Processing   = JAttributeKey.stringKey("graphql.processing.type")

  // Runs `document` on the virtual clock with no enclosing span and returns the finished root span.
  private def run(
    document:       String,
    slowQueryAfter: Option[FiniteDuration] = GraphQLService.DefaultSlowQueryAfter.some
  ): IO[SpanData] =
    TestControl.executeEmbed:
      TestService.tracesTestkit.use: tk =>
        for
          given Tracer[IO] <- tk.tracerProvider.get("test")
          _                <- TestService.run(TestService(OutcomeMapping, slowQueryAfter), document).attempt
          spans            <- tk.finishedSpans
        yield spans.find(_.getAttributes.get(Processing) == "request").get

  test("A successful operation carries only the hash of the document."):
    run("query { ok }").map: span =>
      assertEquals(span.getAttributes.get(Hash), OperationTrace.documentHash("query { ok }"))
      assertEquals(Option(span.getAttributes.get(FullDocument)), None)

  test("A query at or over the slow threshold carries the full document."):
    val doc = "query { slow }"
    run(doc, OutcomeMapping.SlowTime.some).map: span =>
      assertEquals(span.getAttributes.get(FullDocument), doc)

  test("A query under the slow threshold carries the full document."):
    val doc = "query { slow }"
    run(doc, (OutcomeMapping.SlowTime - 1.nano).some).map: span =>
      assertEquals(span.getAttributes.get(FullDocument), doc)

  test("A slow query with no threshold carries no full document."):
    run("query { slow }", none).map: span =>
      assertEquals(Option(span.getAttributes.get(FullDocument)), None)

  test("parse compiles under a validation span."):
    TestService.tracesTestkit.use: tk =>
      for
        given Tracer[IO] <- tk.tracerProvider.get("test")
        service           = TestService(OutcomeMapping)
        parsed           <- service.parse(RequestContext.empty, "query { ok }", None, None)
        spans            <- tk.finishedSpans
      yield
        assert(parsed.hasValue)
        assertEquals(spans.map(_.getName), List("GraphQL Document Validation"))

  test("An internal error result carries the full document."):
    val doc = "query { broken }"
    run(doc).map: span =>
      assertEquals(span.getAttributes.get(FullDocument), doc)

  test("A thrown exception carries the full document."):
    val doc = "query { throws }"
    run(doc).map: span =>
      assertEquals(span.getAttributes.get(FullDocument), doc)

  test("A subscription opens its own span, which carries the full document on an error."):
    val doc = "subscription { broken }"
    run(doc).map: span =>
      assertEquals(span.getName, "subscription")
      assertEquals(span.getAttributes.get(FullDocument), doc)

  test("A subscription that raises carries the full document."):
    val doc = "subscription { throws }"
    run(doc).map: span =>
      assertEquals(span.getAttributes.get(FullDocument), doc)

  // The full document holds at most 64K characters.
  private val MaxLength = 64 * 1024

  test("A full document of 64K characters is not truncated."):
    val doc = "query { broken }".padTo(MaxLength, ' ')
    run(doc).map: span =>
      assertEquals(span.getAttributes.get(FullDocument), doc)

  test("A full document of more than 64K is truncated to 64K, with a note."):
    val doc = "query { broken }".padTo(MaxLength + 1, ' ')
    run(doc).map: span =>
      assertEquals(
        span.getAttributes.get(FullDocument),
        doc.take(MaxLength) + "... (truncated at 65536 of 65537 chars)"
      )
