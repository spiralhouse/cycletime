package io.spiralhouse.cycletime.accounts.tenancy

import io.spiralhouse.cycletime.accounts.AccountsDb
import io.spiralhouse.cycletime.application.context.Principal
import io.spiralhouse.cycletime.application.context.RequestContext
import io.spiralhouse.cycletime.application.context.currentRequestContext
import io.spiralhouse.cycletime.billing.BillingService
import io.spiralhouse.cycletime.domain.exceptions.DomainException
import io.spiralhouse.cycletime.domain.services.TimeProvider
import io.spiralhouse.cycletime.infrastructure.database.ProjectsTable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.exposed.sql.Database
import org.jetbrains.exposed.sql.selectAll
import org.jetbrains.exposed.sql.transactions.TransactionManager
import org.jetbrains.exposed.sql.transactions.experimental.newSuspendedTransaction

/** The team has not paid: its data can be read and exported, not changed. */
class TeamReadOnlyException(reason: String) : DomainException(reason)

/**
 * The one rule that keeps teams apart on a team server.
 *
 * Every repository the application uses is wrapped by a `TenantScoped...` class that asks [teams]
 * what the caller may see. The rule denies by default: a request with no principal, such as code that
 * lost the request context, sees nothing and can change nothing.
 *
 * Background work that acts for a team runs inside [asTeam].
 *
 * @param writeRefusal why a team may not change its data right now, or null if it may
 */
class Tenancy(
    private val database: Database,
    private val writeRefusal: suspend (teamId: String) -> String? = { null }
) {
    /** The teams the current caller belongs to; empty when there is no caller. */
    suspend fun teams(): Set<String> {
        val principal = currentRequestContext()?.principal
        return if (principal == null || principal.isLocalOwner) emptySet() else principal.teamIds
    }

    /** The team of each project the caller can see. */
    suspend fun projects(): Map<String, String> {
        val teams = teams()
        if (teams.isEmpty()) return emptyMap()
        return tx {
            ProjectsTable.select(ProjectsTable.id, ProjectsTable.teamId)
                .where { ProjectsTable.teamId inList teams }
                .associate { it[ProjectsTable.id].value to it[ProjectsTable.teamId]!! }
        }
    }

    suspend fun requireWritable(teamId: String) {
        writeRefusal(teamId)?.let { throw TeamReadOnlyException(it) }
    }

    /** Joins the caller's transaction when there is one, as the Exposed repositories do. */
    suspend fun <T> tx(block: suspend () -> T): T =
        if (TransactionManager.currentOrNull() != null) block()
        else newSuspendedTransaction(Dispatchers.IO, database) { block() }
}

/** Runs [block] with access to one team, for background work such as sync. */
suspend fun <T> asTeam(teamId: String, actor: String, block: suspend () -> T): T {
    val principal = Principal("system:$actor", actor, setOf(teamId), isLocalOwner = false)
    return withContext(RequestContext(principal)) { block() }
}

/** The [Tenancy] of a running team server: a team that has not paid is read-only. */
fun teamTenancy(database: Database, time: TimeProvider): Tenancy {
    val billing = BillingService(AccountsDb(database, time), null, testMode = true, baseUrl = "")
    return Tenancy(database) { team -> billing.access(team).takeIf { !it.writable }?.reason }
}
