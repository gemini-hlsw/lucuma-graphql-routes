// Copyright (c) 2016-2026 Association of Universities for Research in Astronomy, Inc. (AURA)
// For license information see LICENSE or https://opensource.org/licenses/BSD-3-Clause

package lucuma.graphql.routes

import cats.effect.*
import cats.implicits.*
import clue.ResponseException
import io.circe.Json
import io.circe.JsonObject
import io.circe.literal.*

import scala.concurrent.duration.*

class SubscriptionCompleteSuite extends BaseSuite:

  val graphQLService: GraphQLService[IO] =
    TestService(TestMapping)

  test("server sends Complete when the source stream ends, and a later client Complete is a no-op"):
    // The client sends no `complete` before the stream ends, so the stream can only end because
    // the server sends `Complete`. The id is gone from the server-side map by then, so the late
    // client cleanup changes nothing. TestMapping's Subscription.echo emits exactly 3 results and
    // then ends.
    val vars = JsonObject("abc" -> Json.fromString("foo"))
    openSubscription(none, """subscription($abc: String) { echo(s: $abc) }""", vars.some).use: (sub, cleanup) =>
      for
        obt <- sub.compile.toList.timeout(5.seconds)
        _   <- cleanup
      yield assertEquals(obt, List.fill(3)(json"""{ "echo": "foo" }"""))

  test("a failure of the source stream gives the client the results so far, then an error message"):
    for
      errorRef <- IO.ref(Option.empty[ResponseException[Json]])
      results  <- subscription(
                    bearerToken = none,
                    query       = "subscription { failing }",
                    mutations   = Right(IO.unit),
                    variables   = none,
                    onError     = e => errorRef.set(Some(e))
                  )
      err      <- errorRef.get
    yield
      assertEquals(results, List(json"""{"failing":"first"}""", json"""{"failing":"second"}"""))
      val message = err.map(_.errors.head.message)
      assert(message.exists(_.matches(InternalErrorSuite.ClientMessage.regex)), s"expected an internal error via onError, got: $err")
      // TestMapping's `failing` raises "boom", which must not reach the client.
      assert(!message.exists(_.contains("boom")), s"the client got the exception message: $err")
