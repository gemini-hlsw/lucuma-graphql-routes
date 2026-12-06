// Copyright (c) 2016-2026 Association of Universities for Research in Astronomy, Inc. (AURA)
// For license information see LICENSE or https://opensource.org/licenses/BSD-3-Clause

package lucuma.graphql.routes

import cats.Applicative
import cats.syntax.all.*
import org.http4s.headers.Authorization

/**
 * Turns the credentials of a client into an `Auth` result. One instance serves the whole server.
 */
trait Authenticator[F[_]]:

  def authenticate(credentials: Credentials[F]): F[Auth]

object Authenticator:

  def apply[F[_]](f: Credentials[F] => F[Auth]): Authenticator[F] =
    f(_)

  /**
   * Authenticates all clients with empty context.
   */
  def open[F[_]: Applicative]: Authenticator[F] =
    apply(_ => Auth.Authenticated(RequestContext.empty).pure[F])

  /**
   * Gives `f` the parsed `Authorization` value of the credentials. A value that does not parse
   * gives `Auth.Denied`, and `f` does not run.
   */
  def authorization[F[_]: Applicative](f: Option[Authorization] => F[Auth]): Authenticator[F] =
    apply: credentials =>
      credentials.authorization.traverse(Authorization.parse) match
        case Right(auth) => f(auth)
        case Left(_)     => Auth.Denied(s"${credentials.authorizationField} is malformed.").pure[F]
