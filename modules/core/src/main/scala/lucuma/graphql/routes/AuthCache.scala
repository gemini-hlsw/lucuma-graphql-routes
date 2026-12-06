// Copyright (c) 2016-2026 Association of Universities for Research in Astronomy, Inc. (AURA)
// For license information see LICENSE or https://opensource.org/licenses/BSD-3-Clause

package lucuma.graphql.routes

import cats.effect.Ref
import cats.effect.Resource
import cats.effect.Temporal
import cats.effect.Unique
import cats.effect.syntax.all.*
import cats.syntax.all.*

import scala.concurrent.duration.FiniteDuration

/**
 * @param ttl
 *   how long each result stays cached
 * @param cacheDenials
 *   also cache `Auth.Denied` results. This is off by default, so clients can retry with a fixed token.
 * @param maxEntries
 *   the most entries the cache holds at once.
 */
final case class AuthCacheConfig(
  ttl:          FiniteDuration,
  cacheDenials: Boolean = false,
  maxEntries:   Int = 1024
)

object AuthCache:

  private final case class Entry[F[_]](token: Unique.Token, auth: F[Auth], expiry: FiniteDuration)

  /**
   * Puts a cache in front of `authenticator`. Clients with the same `key` share one result, so
   * `key` must cover every credential value that `authenticator` reads. Failures are never cached.
   */
  def cached[F[_]: Temporal, K](
    authenticator: Authenticator[F],
    config:        AuthCacheConfig
  )(key: Credentials[F] => K): Resource[F, Authenticator[F]] =
    memo[F, K](config).map: cache =>
      Authenticator(credentials => cache(key(credentials), authenticator.authenticate(credentials)))

  // Runs `lookup` only on a cache miss.
  private def memo[F[_]: Temporal as F, K](config: AuthCacheConfig): Resource[F, (K, => F[Auth]) => F[Auth]] =
    require(config.maxEntries > 0, s"maxEntries must be positive, but got ${config.maxEntries}")
    require(config.ttl > FiniteDuration(0, "millis"), s"ttl must be positive, but got ${config.ttl}")
    Ref
      .of[F, Map[K, Entry[F]]](Map.empty)
      .toResource
      .flatMap: cache =>

        // Removes the entries that expired, once every `ttl`.
        val cleanup =
          (F.sleep(config.ttl) *> F.monotonic.flatMap(now => cache.update(_.filter(_._2.expiry > now)))).foreverM.background

        // Updates the entry for `key`, unless a later call replaced it.
        def settle(key: K, token: Unique.Token)(f: Entry[F] => Option[Entry[F]]): F[Unit] =
          cache.update: entries =>
            entries.get(key) match
              case Some(entry) if entry.token == token => f(entry).fold(entries - key)(entries.updated(key, _))
              case _                                   => entries

        def evict(key: K, token: Unique.Token): F[Unit] =
          settle(key, token)(_ => none)

        // Keeps only the result in the entry, so the entry no longer holds the lookup.
        def store(key: K, token: Unique.Token, auth: Auth): F[Unit] =
          settle(key, token)(_.copy(auth = auth.pure[F]).some)

        // The unexpired entry for `key`, if any.
        def getEntry(key: K, now: FiniteDuration): F[Option[Entry[F]]] =
          cache.get.map(_.get(key).filter(_.expiry > now))

        // Removes expired entries, then the entries that expire soonest, to make room for a new one.
        def evictToLimit(entries: Map[K, Entry[F]], now: FiniteDuration): Map[K, Entry[F]] =
          if entries.size < config.maxEntries then entries
          else
            val live   = entries.filter(_._2.expiry > now)
            val overBy = live.size - config.maxEntries + 1
            if overBy <= 0 then live
            else live -- live.toList.sortBy(_._2.expiry).take(overBy).map(_._1)

        def miss(key: K, lookup: => F[Auth], now: FiniteDuration): F[Auth] =
          for
            token    <- F.unique
            memo     <- lookup
                          .flatTap:
                            case Auth.Denied(_) if !config.cacheDenials => evict(key, token)
                            case auth                                   => store(key, token, auth)
                          .onError { case _ => evict(key, token) }
                          .memoize
            response <- cache.flatModify: entries =>
                          entries.get(key) match
                            case Some(entry) if entry.expiry > now => (entries, entry.auth)
                            case _                                 =>
                              (evictToLimit(entries, now) + (key -> Entry(token, memo, now + config.ttl)), memo)
          yield response

        cleanup.as: (key, lookup) =>
          F.monotonic.flatMap: now =>
            getEntry(key, now).flatMap(_.fold(miss(key, lookup, now))(_.auth))
