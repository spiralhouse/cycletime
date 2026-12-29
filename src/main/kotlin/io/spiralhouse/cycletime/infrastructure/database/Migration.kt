package io.spiralhouse.cycletime.infrastructure.database

import io.spiralhouse.cycletime.accounts.Accounts20
import io.spiralhouse.cycletime.accounts.Accounts21
import io.spiralhouse.cycletime.accounts.Accounts53
import io.spiralhouse.cycletime.billing.Billing40
import io.spiralhouse.cycletime.settings.SessionUseMigration
import io.spiralhouse.cycletime.settings.SettingsMigration
import org.jetbrains.exposed.sql.Transaction

/**
 * One numbered schema change.
 *
 * H2 commits DDL on its own, so write [apply] so that running it again is harmless
 * (`SchemaUtils.create`, `ADD COLUMN IF NOT EXISTS`). Ranges: 1-9 runtime, 10-19 core,
 * 20-29 accounts, 30-39 sync, 40-49 billing, 50-59 settings and dashboard.
 *
 * A released migration is never edited; add a new one.
 */
class Migration(val version: Int, val name: String, val apply: Transaction.() -> Unit)

/** Every migration the program knows. A feature adds one line per migration. */
object Migrations {
    val ALL: List<Migration> = listOf(
        BaselineMigration,
        Migration(10, "core tasks") { CoreMigrations.run(this) },
        Accounts20,
        Accounts21,
        Billing40,
        SettingsMigration,
        SessionUseMigration,
        Migration(52, "session client names") {
            exec("ALTER TABLE client_sessions ADD COLUMN IF NOT EXISTS client_name VARCHAR(100)")
        },
        Accounts53,
        Migration(54, "tasks taken over between a person's sessions") {
            exec(
                "CREATE TABLE IF NOT EXISTS task_takeovers (issue_id VARCHAR(100) NOT NULL, " +
                    "client_session VARCHAR(200) NOT NULL, program VARCHAR(100), taken_at TIMESTAMP NOT NULL, " +
                    "PRIMARY KEY (issue_id, client_session))"
            )
        },
        // A migration that has gone out in a build is never changed, only followed by another.
        Migration(55, "takeover notes go with their task") {
            exec("DELETE FROM task_takeovers WHERE issue_id NOT IN (SELECT id FROM issues)")
            exec(
                "ALTER TABLE task_takeovers ADD CONSTRAINT IF NOT EXISTS fk_task_takeovers_issue_id__id " +
                    "FOREIGN KEY (issue_id) REFERENCES issues(id) ON DELETE CASCADE"
            )
        }
    )
}
