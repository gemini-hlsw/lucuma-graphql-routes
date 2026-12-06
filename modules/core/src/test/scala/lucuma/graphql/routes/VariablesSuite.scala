// Copyright (c) 2016-2026 Association of Universities for Research in Astronomy, Inc. (AURA)
// For license information see LICENSE or https://opensource.org/licenses/BSD-3-Clause

package lucuma.graphql.routes

import cats.effect.*
import cats.implicits.*
import io.circe.Json
import io.circe.literal.*

import BaseSuite.ClientOption
import BaseSuite.ClientOption.*

// This suite tests that variables make it through.

class VariablesSuite extends BaseSuite:
  val graphQLService: GraphQLService[IO] =
    TestService(TestMapping)

  def testQuery(option: ClientOption): IO[Unit] =
    expect(
      bearerToken = none,
      query       = """query($abc: String) { echo(s: $abc) }""",
      expected    = Right(json"""{ "echo": "foo" }"""),
      variables   = Json.obj("abc" -> Json.fromString("foo")).asObject,
      client      = option
    )

  test("[http] Variables should be passed."):
    testQuery(Http)

  test("[ws, one-off] Variables should be passed."):
    testQuery(Ws)
