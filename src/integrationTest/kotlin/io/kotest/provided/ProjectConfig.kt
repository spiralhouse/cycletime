package io.kotest.provided

import io.kotest.core.config.AbstractProjectConfig
import org.jetbrains.exposed.sql.Database

/** Kotest finds this class by its name. */
class ProjectConfig : AbstractProjectConfig() {
    init {
        // Exposed remembers for each thread which database it saw first; a thread that looks while none
        // is registered can never use one afterwards, even one passed to it. So an empty database stays
        // registered for the whole run, and code that relies on the default finds no tables in it.
        Database.connect("jdbc:h2:mem:no_database_given", driver = "org.h2.Driver")
    }
}
