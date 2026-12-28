package io.spiralhouse.cycletime.accounts

import io.spiralhouse.cycletime.infrastructure.database.Migration
import org.jetbrains.exposed.sql.SchemaUtils
import org.jetbrains.exposed.sql.Table
import org.jetbrains.exposed.sql.kotlin.datetime.timestamp

object UsersTable : Table("users") {
    val id = varchar("id", 36)
    val githubId = long("github_id").uniqueIndex()
    val login = varchar("login", 100)
    val displayName = varchar("display_name", 255)
    val createdAt = timestamp("created_at")

    override val primaryKey = PrimaryKey(id)
}

object TeamsTable : Table("teams") {
    val id = varchar("id", 36)
    val name = varchar("name", 100)
    val createdAt = timestamp("created_at")

    override val primaryKey = PrimaryKey(id)
}

object MembershipsTable : Table("memberships") {
    val teamId = varchar("team_id", 36).references(TeamsTable.id)
    val userId = varchar("user_id", 36).references(UsersTable.id).index()
    val role = varchar("role", 10)
    val createdAt = timestamp("created_at")

    override val primaryKey = PrimaryKey(teamId, userId)
}

object InvitationsTable : Table("invitations") {
    val id = varchar("id", 36)
    val teamId = varchar("team_id", 36).references(TeamsTable.id).index()
    val tokenHash = varchar("token_hash", 64).uniqueIndex()
    val role = varchar("role", 10)
    val invitedBy = varchar("invited_by", 36).references(UsersTable.id)
    val createdAt = timestamp("created_at")
    val expiresAt = timestamp("expires_at")
    val acceptedAt = timestamp("accepted_at").nullable()
    val acceptedBy = varchar("accepted_by", 36).nullable()
    val revokedAt = timestamp("revoked_at").nullable()

    override val primaryKey = PrimaryKey(id)
}

object ApiTokensTable : Table("api_tokens") {
    val id = varchar("id", 36)
    val teamId = varchar("team_id", 36).references(TeamsTable.id)
    val userId = varchar("user_id", 36).references(UsersTable.id).index()
    val name = varchar("name", 100)
    val tokenHash = varchar("token_hash", 64).uniqueIndex()
    val createdAt = timestamp("created_at")
    val expiresAt = timestamp("expires_at").nullable()
    val lastUsedAt = timestamp("last_used_at").nullable()
    val revokedAt = timestamp("revoked_at").nullable()

    override val primaryKey = PrimaryKey(id)
}

object WebSessionsTable : Table("web_sessions") {
    val idHash = varchar("id_hash", 64)
    val userId = varchar("user_id", 36).references(UsersTable.id).index()
    val createdAt = timestamp("created_at")
    val expiresAt = timestamp("expires_at")

    override val primaryKey = PrimaryKey(idHash)
}

object AccountAuditTable : Table("account_audit") {
    val id = long("id").autoIncrement()
    val teamId = varchar("team_id", 36).nullable().index()
    val actorId = varchar("actor_id", 36).nullable()
    val action = varchar("action", 60)
    val detail = varchar("detail", 500)
    val at = timestamp("at")

    override val primaryKey = PrimaryKey(id)
}

object OAuthClientsTable : Table("oauth_clients") {
    val clientId = varchar("client_id", 500)
    val name = varchar("name", 200)
    val redirectUris = text("redirect_uris") // one per line
    val origin = varchar("origin", 10) // "dcr" or "cimd"
    val createdAt = timestamp("created_at")
    val expiresAt = timestamp("expires_at").nullable() // cache lifetime of a metadata document

    override val primaryKey = PrimaryKey(clientId)
}

/** One sign-in of one client for one person and team; its tokens live and die with it. */
object OAuthGrantsTable : Table("oauth_grants") {
    val id = varchar("id", 36)
    val clientId = varchar("client_id", 500)
    val clientName = varchar("client_name", 200)
    val userId = varchar("user_id", 36).references(UsersTable.id).index()
    val teamId = varchar("team_id", 36).references(TeamsTable.id)
    val resource = varchar("resource", 500)
    val scope = varchar("scope", 100)
    val createdAt = timestamp("created_at")
    val lastUsedAt = timestamp("last_used_at").nullable()
    val revokedAt = timestamp("revoked_at").nullable()

    override val primaryKey = PrimaryKey(id)
}

object OAuthCodesTable : Table("oauth_codes") {
    val codeHash = varchar("code_hash", 64)
    val grantId = varchar("grant_id", 36).references(OAuthGrantsTable.id)
    val redirectUri = varchar("redirect_uri", 500)
    val codeChallenge = varchar("code_challenge", 128)
    val expiresAt = timestamp("expires_at")
    val usedAt = timestamp("used_at").nullable()

    override val primaryKey = PrimaryKey(codeHash)
}

object OAuthTokensTable : Table("oauth_tokens") {
    val tokenHash = varchar("token_hash", 64)
    val grantId = varchar("grant_id", 36).references(OAuthGrantsTable.id).index()
    val kind = varchar("kind", 8) // "access" or "refresh"
    val expiresAt = timestamp("expires_at")
    val usedAt = timestamp("used_at").nullable() // set when a refresh token is rotated

    override val primaryKey = PrimaryKey(tokenHash)
}

val ACCOUNT_TABLES: List<Table> = listOf(
    UsersTable, TeamsTable, MembershipsTable, InvitationsTable, ApiTokensTable, WebSessionsTable, AccountAuditTable,
    OAuthClientsTable, OAuthGrantsTable, OAuthCodesTable, OAuthTokensTable
)

val Accounts21 = Migration(21, "projects and sessions belong to teams") {
    exec("ALTER TABLE projects ADD COLUMN IF NOT EXISTS team_id VARCHAR(36)")
    exec("ALTER TABLE session_states ADD COLUMN IF NOT EXISTS team_id VARCHAR(36)")
    exec("CREATE INDEX IF NOT EXISTS projects_team_id ON projects (team_id)")
    // Project keys become unique per team, or one team's names would be refused because of another's.
    // Projects without a team (local mode) share one scope, so there they stay unique as before.
    exec("ALTER TABLE projects ADD COLUMN IF NOT EXISTS key_scope VARCHAR(36) GENERATED ALWAYS AS (COALESCE(team_id, ''))")
    exec("CREATE UNIQUE INDEX IF NOT EXISTS projects_scope_key ON projects (key_scope, project_key)")
    exec("ALTER TABLE projects DROP CONSTRAINT IF EXISTS projects_project_key_unique")
    exec("DROP INDEX IF EXISTS projects_project_key_unique")
}

/** Sessions from before have no owner, so nobody can use them any more; their clients start new ones. */
val Accounts53 = Migration(53, "agent sessions belong to their user") {
    exec("ALTER TABLE session_states ADD COLUMN IF NOT EXISTS owner_id VARCHAR(36)")
}

val Accounts20 = Migration(20, "accounts, teams and agent sign-in tables") {
    SchemaUtils.create(*ACCOUNT_TABLES.toTypedArray())
}
