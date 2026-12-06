// Copyright (c) 2016-2026 Association of Universities for Research in Astronomy, Inc. (AURA)
// For license information see LICENSE or https://opensource.org/licenses/BSD-3-Clause

package lucuma.graphql.routes

import grackle.QueryCompiler.IntrospectionLevel

import scala.concurrent.duration.*

/** What the routes do with a client that sends no credentials. */
enum AnonymousPolicy:

  /** The client can read the schema and nothing else. This is the default. */
  case IntrospectionOnly

  /** The client gets the full service with an empty context. */
  case Allow

  /** The client gets status 403, or close code 4403. */
  case Deny

/**
 * The paths, policies and limits of one set of routes. Endpoints can share a path.
 *
 * @param keepAlive
 *   interval between `ping` frames on web sockets
 * @param introspection
 *   which introspection queries the service allows: `Full`, `TypenameOnly` or `Disabled`
 * @param slowQueryAfter
 *   queries that take this long or longer get their full document in the trace
 */
final case class RoutesConfig(
  graphQLPath:    String = "graphql",
  wsPath:         String = "ws",
  playgroundPath: String = "playground.html",
  keepAlive:      FiniteDuration = RoutesConfig.DefaultKeepAlive,
  anonymous:      AnonymousPolicy = AnonymousPolicy.IntrospectionOnly,
  introspection:  IntrospectionLevel = IntrospectionLevel.Full,
  slowQueryAfter: Option[FiniteDuration] = Some(RoutesConfig.DefaultSlowQueryAfter)
)

object RoutesConfig:

  /** The default for `keepAlive`: 12 seconds. */
  val DefaultKeepAlive: FiniteDuration = 12.seconds

  /** The default for `slowQueryAfter`: two seconds. */
  val DefaultSlowQueryAfter: FiniteDuration = 2.seconds

  /** The GraphQL endpoint at `graphql`, the web socket at `ws`, the playground at `playground.html`. */
  val Default: RoutesConfig = RoutesConfig()

  /** The GraphQL endpoint, the web socket endpoint and the playground, all at `path`. */
  def singlePath(path: String): RoutesConfig =
    RoutesConfig(graphQLPath = path, wsPath = path, playgroundPath = path)
