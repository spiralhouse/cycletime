package io.spiralhouse.cycletime.test.utils

import io.spiralhouse.cycletime.infrastructure.database.Migrations
import org.jetbrains.exposed.sql.Transaction

/**
 * The schema the product itself creates: every migration, in order. Tests use this instead of
 * listing tables, so a new table or column cannot be missing from a test database.
 */
fun Transaction.createProductSchema() {
    Migrations.ALL.sortedBy { it.version }.forEach { it.apply(this) }
}

/** Empties the database again, whatever tables the migrations made. */
fun Transaction.dropProductSchema() {
    exec("DROP ALL OBJECTS")
}
