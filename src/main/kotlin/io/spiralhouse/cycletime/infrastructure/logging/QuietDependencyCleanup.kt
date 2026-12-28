package io.spiralhouse.cycletime.infrastructure.logging

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.turbo.TurboFilter
import ch.qos.logback.core.spi.FilterReply
import org.slf4j.Marker

/**
 * On shutdown Ktor's injector tries to clean up each dependency under its supertypes too, and
 * warns with a stack trace for every supertype that several share. Nothing is skipped: each is
 * also cleaned up under its own type.
 */
class QuietDependencyCleanup : TurboFilter() {
    override fun decide(
        marker: Marker?,
        logger: Logger?,
        level: Level?,
        format: String?,
        params: Array<out Any>?,
        t: Throwable?
    ): FilterReply {
        val noise = t?.javaClass?.simpleName == "AmbiguousDependencyException" &&
            format?.startsWith("Exception during cleanup for") == true
        return if (noise) FilterReply.DENY else FilterReply.NEUTRAL
    }
}
