// Copyright (c) 2016-2026 Association of Universities for Research in Astronomy, Inc. (AURA)
// For license information see LICENSE or https://opensource.org/licenses/BSD-3-Clause

package lucuma.graphql.routes

import cats.effect.*
import clue.ResponseException
import io.circe.Json


class ValidationSuite extends BaseSuite:

  val graphQLService: GraphQLService[IO] =
    TestService(TestMapping)

  def testSubscription: IO[Unit] =
      subscriptionExpect(
        bearerToken = None,
        query       = "subscription { x }",
        mutations   = Right(IO.unit),
        expected    = Nil,
        variables   = None
      )

  test("[ws, subscription] invalid query should raise ResponseException"):
    interceptIO[ResponseException[Json]](testSubscription)
