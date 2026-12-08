// Copyright (c) 2016-2026 Association of Universities for Research in Astronomy, Inc. (AURA)
// For license information see LICENSE or https://opensource.org/licenses/BSD-3-Clause

package lucuma.graphql.routes

import cats.MonadThrow
import cats.data.NonEmptyList
import cats.effect.Sync
import cats.syntax.all.*
import clue.model.*
import grackle.Problem
import org.typelevel.log4cats.Logger

import java.util.UUID

/**
 * Reports unexpected errors. The message of an exception can hold internal details, such as an SQL
 * statement and its bound values, so it never goes to the client. The client gets a generic message
 * with a short reference instead, and the log gets the full exception with the same reference.
 * `newUuid` gives the random UUID that a reference comes from.
 */
private[routes] final class InternalErrors[F[_]: {MonadThrow, Logger as L}](newUuid: F[UUID]):

  /**
   * Logs `err` under a new reference, with `context` to say where it happened. Returns the message
   * for the client.
   *
   * This never fails, because the caller still has to send the client its error message. If the
   * reference cannot be made or logged, the message is `FallbackMessage`, which has no reference:
   * one that is not in the log would not help anyone.
   */
  def report(err: Throwable, context: => String): F[String] =
    newUuid
      .map(_.toString.take(InternalErrors.ReferenceLength))
      .flatMap: ref =>
        L.error(err)(s"Internal error $ref: $context").as(InternalErrors.clientMessage(ref))
      .handleError(_ => InternalErrors.FallbackMessage)

  /** Like `report`, as the errors of a GraphQL response. */
  def graphQLErrors(err: Throwable, context: => String): F[GraphQLErrors] =
    report(err, context).map(m => NonEmptyList.one(mkGraphqlError(Problem(m))))

private[routes] object InternalErrors:

  /**
   * References need only be unique enough to find an error in the log, not unpredictable, so a
   * plain random UUID does.
   */
  def apply[F[_]: {Sync as F, Logger}]: InternalErrors[F] =
    new InternalErrors(F.delay(UUID.randomUUID()))

  /** The number of hex digits in a reference. */
  val ReferenceLength: Int = 8

  /** The message that the client gets for the internal error with reference `ref`. */
  def clientMessage(ref: String): String =
    s"Internal error (reference $ref)."

  /** The message that the client gets when the error cannot be reported with a reference. */
  val FallbackMessage: String = "Internal error."
