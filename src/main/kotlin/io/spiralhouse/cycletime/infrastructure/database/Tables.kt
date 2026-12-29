package io.spiralhouse.cycletime.infrastructure.database

import io.spiralhouse.cycletime.accounts.ACCOUNT_TABLES
import io.spiralhouse.cycletime.billing.BILLING_TABLES
import io.spiralhouse.cycletime.settings.SettingsTable
import org.jetbrains.exposed.sql.ReferenceOption
import org.jetbrains.exposed.dao.id.EntityID
import org.jetbrains.exposed.dao.id.IdTable
import org.jetbrains.exposed.sql.Column
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp

object ProjectsTable : IdTable<String>("projects") {
    override val id: Column<EntityID<String>> = varchar("id", 100).entityId()
    val name = varchar("name", 255)
    val description = text("description").nullable()
    val status = varchar("status", 50).default("active")
    val key = varchar("project_key", 12).nullable()
    val nextIssueNumber = integer("next_issue_number").default(1)
    val createdAt = timestamp("created_at")
    val updatedAt = timestamp("updated_at")
    val deletedAt = timestamp("deleted_at").nullable()

    /** The owning team on a team server; null in local mode. */
    val teamId = varchar("team_id", 36).nullable().index()

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, deletedAt, id)
        // Not unique: on a team server each team numbers its own projects.
        index(false, key)
    }
}

object IssuesTable : IdTable<String>("issues") {
    override val id: Column<EntityID<String>> = varchar("id", 100).entityId()
    val projectId = varchar("project_id", 100).references(ProjectsTable.id).nullable()
    val parentId = varchar("parent_id", 100).references(IssuesTable.id).nullable()
    val title = varchar("title", 255)
    val description = text("description").nullable()
    val type = varchar("issue_type", 20)
    val status = varchar("status", 50).default("todo")
    val priority = integer("priority").default(0)
    val estimate = integer("estimate").nullable()
    val assigneeId = varchar("assignee_id", 100).nullable()
    val number = integer("issue_number").nullable()
    val position = integer("position").nullable()
    val blockedReason = text("blocked_reason").nullable()
    val claimedBy = varchar("claimed_by", 200).nullable()
    val claimedAt = timestamp("claimed_at").nullable()
    val createdAt = timestamp("created_at")
    val updatedAt = timestamp("updated_at")
    val deletedAt = timestamp("deleted_at").nullable()

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, projectId)
        index(false, parentId)
        index(false, status)
        index(false, assigneeId)
        index(false, projectId, type, status)
        index(false, deletedAt, parentId)
        uniqueIndex(projectId, number)
    }
}

object IssueDependenciesTable : Table("issue_dependencies") {
    val id = varchar("id", 100)
    val blockerId = varchar("blocker_id", 100).references(IssuesTable.id)
    val blockedId = varchar("blocked_id", 100).references(IssuesTable.id)
    val dependencyType = varchar("dependency_type", 20).default("blocks")
    val createdAt = timestamp("created_at")

    override val primaryKey = PrimaryKey(id)

    init {
        uniqueIndex(blockerId, blockedId)
        index(false, blockerId)
        index(false, blockedId)
    }
}

object IssueLabelsTable : Table("issue_labels") {
    val issueId = varchar("issue_id", 100).references(IssuesTable.id)
    val label = varchar("label", 100)

    override val primaryKey = PrimaryKey(issueId, label)

    init {
        index(false, issueId)
        index(false, label)
    }
}

object SessionStatesTable : IdTable<String>("session_states") {
    override val id: Column<EntityID<String>> = varchar("id", 100).entityId()
    val sessionKey = varchar("session_key", 100)
    val projectId = varchar("project_id", 100).references(ProjectsTable.id).nullable()
    val currentContext = text("current_context").nullable()
    val lastActivity = timestamp("last_activity")
    val createdAt = timestamp("created_at")
    val updatedAt = timestamp("updated_at")
    val teamId = varchar("team_id", 36).nullable()
    val ownerId = varchar("owner_id", 36).nullable()

    override val primaryKey = PrimaryKey(id)

    init {
        uniqueIndex(sessionKey)
        index(false, lastActivity)
        index(false, projectId)
    }
}

object WorkflowsTable : IdTable<String>("workflows") {
    override val id: Column<EntityID<String>> = varchar("id", 100).entityId()
    val name = varchar("name", 255)
    val description = text("description").nullable()
    val initialStatus = varchar("initial_status", 50)
    val allowedStatuses = text("allowed_statuses") // JSON array of status names
    val createdAt = timestamp("created_at")
    val updatedAt = timestamp("updated_at")
    val deletedAt = timestamp("deleted_at").nullable()

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, name)
        index(false, initialStatus)
        index(false, deletedAt, id)
    }
}

object AuditLogsTable : IdTable<String>("audit_logs") {
    override val id: Column<EntityID<String>> = varchar("id", 100).entityId()
    val entityType = varchar("entity_type", 50)
    val entityId = varchar("entity_id", 100)
    val operation = varchar("operation", 50)
    val purgedBy = varchar("purged_by", 100)
    val timestamp = timestamp("timestamp")
    val metadata = text("metadata").nullable() // JSON metadata

    override val primaryKey = PrimaryKey(id)

    init {
        index(false, entityId)
        index(false, entityType)
        index(false, timestamp)
    }
}

/** Which project a caller's folder belongs to. */
object WorkspacesTable : Table("workspaces") {
    val path = varchar("path", 1000)
    val projectId = varchar("project_id", 100)
    val boundAt = timestamp("bound_at")

    override val primaryKey = PrimaryKey(path)
}

/** When each agent session was last heard from, so that its claims can lapse. */
object ClientSessionsTable : Table("client_sessions") {
    val id = varchar("id", 200)
    val lastSeenAt = timestamp("last_seen_at")
    val clientName = varchar("client_name", 100).nullable()

    override val primaryKey = PrimaryKey(id)
}

/** Which session a task was taken from by another one of the same person. */
object TaskTakeoversTable : Table("task_takeovers") {
    val issueId = varchar("issue_id", 100).references(IssuesTable.id, onDelete = ReferenceOption.CASCADE)
    val clientSession = varchar("client_session", 200)
    val program = varchar("program", 100).nullable()
    val takenAt = timestamp("taken_at")

    override val primaryKey = PrimaryKey(issueId, clientSession)
}

/**
 * Central registry for all database tables.
 *
 * This ensures compile-time safety - if a table is added to the codebase
 * but not registered here, it won't be created in the schema.
 *
 * IMPORTANT: Tables are listed in dependency order:
 * 1. Independent tables first (no foreign keys)
 * 2. Dependent tables after their dependencies
 *
 * This ordering is critical for schema creation to avoid foreign key errors.
 */
object TableRegistry {
    /**
     * All tables in dependency order.
     * When adding a new table:
     * 1. Add the table object to Tables.kt
     * 2. Add it to this list in the correct position based on dependencies
     * 3. That's it! DatabaseConfig and TestSupport will automatically use it
     */
    val ALL_TABLES = listOf(
        // Independent tables (no foreign keys)
        ProjectsTable,
        WorkflowsTable,
        AuditLogsTable,
        WorkspacesTable,
        ClientSessionsTable,
        SettingsTable,

        // Tables with dependencies on ProjectsTable
        IssuesTable,        // References ProjectsTable
        SessionStatesTable, // References ProjectsTable

        // Tables with dependencies on IssuesTable
        IssueDependenciesTable, // References IssuesTable
        IssueLabelsTable,       // References IssuesTable
        TaskTakeoversTable      // References IssuesTable
    ) + ACCOUNT_TABLES + BILLING_TABLES

    /**
     * Validates that all table objects are registered.
     * Could be extended with compile-time checks via annotation processing.
     */
    fun validate() {
        val tableNames = ALL_TABLES.map { it.tableName }.toSet()
        val duplicates = ALL_TABLES.groupingBy { it.tableName }
            .eachCount()
            .filter { it.value > 1 }
            .keys

        require(duplicates.isEmpty()) {
            "Duplicate table names found in registry: $duplicates"
        }
    }
}
