// Copyright (c) 2016-2026 Association of Universities for Research in Astronomy, Inc. (AURA)
// For license information see LICENSE or https://opensource.org/licenses/BSD-3-Clause

package lucuma.graphql.routes

import io.circe.JsonObject
import org.http4s.Header
import org.http4s.Request
import org.http4s.headers.Authorization

/**
 * Credentials of a client, from an HTTP request or a web socket payload.
 *
 * @param source
 *   the transport name, for log messages
 * @param authorizationField
 *   the `Authorization` field name, for messages to the client
 */
enum Credentials[F[_]](
  private[routes] val source:             String,
  private[routes] val authorizationField: String
):

  /**
   * An HTTP request of a query or a mutation. Read headers or cookies, not the body.
   * The routes read the body after authentication.
   */
  case Http(request: Request[F]) extends Credentials[F]("HTTP request", "Authorization header")

  /** The payload of the `connection_init` message of a web socket, or `None` if it has none. */
  case WebSocket(payload: Option[JsonObject]) extends Credentials[F]("connection_init", "Authorization property")

  /**
   * The raw `Authorization` value, or `None` if the client sent none. The value is not parsed.
   */
  def authorization: Option[String] =
    this match
      case Http(request)      => request.headers.get(Header[Authorization].name).map(_.head.value)
      case WebSocket(payload) => payload.flatMap(_("Authorization")).flatMap(_.asString)
