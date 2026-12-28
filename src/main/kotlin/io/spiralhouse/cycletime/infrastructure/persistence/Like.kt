package io.spiralhouse.cycletime.infrastructure.persistence

import org.jetbrains.exposed.sql.LikePattern

/** Matches [text] anywhere, with its own % and _ taken literally. */
internal fun containing(text: String): LikePattern =
    LikePattern.ofLiteral(text).let { LikePattern("%${it.pattern}%", it.escapeChar) }
