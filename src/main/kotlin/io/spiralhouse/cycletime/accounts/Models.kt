package io.spiralhouse.cycletime.accounts

import kotlinx.datetime.Instant

enum class Role {
    OWNER, ADMIN, MEMBER;

    val wire: String get() = name.lowercase()

    /** Owners manage everyone; admins manage admins and members. */
    fun canManage(other: Role): Boolean = when (this) {
        OWNER -> true
        ADMIN -> other != OWNER
        MEMBER -> false
    }

    companion object {
        fun parse(value: String?): Role? = entries.firstOrNull { it.wire == value }
    }
}

data class User(val id: String, val githubId: Long, val login: String, val displayName: String)

data class Team(val id: String, val name: String, val createdAt: Instant)

data class TeamMembership(val team: Team, val role: Role)

data class Member(val user: User, val role: Role, val joinedAt: Instant)

data class Invitation(
    val id: String,
    val teamId: String,
    val role: Role,
    val invitedBy: String,
    val expiresAt: Instant
)

data class ApiToken(
    val id: String,
    val teamId: String,
    val userId: String,
    val name: String,
    val createdAt: Instant,
    val expiresAt: Instant?,
    val lastUsedAt: Instant?,
    val revokedAt: Instant?
)

data class AuditEntry(val teamId: String?, val actorId: String?, val action: String, val detail: String, val at: Instant)

/** A request that the signed-in person is not allowed to make, or that cannot be carried out. */
class AccountException(val kind: Kind, message: String) : RuntimeException(message) {
    enum class Kind { NOT_FOUND, FORBIDDEN, CONFLICT, INVALID }

    companion object {
        fun notFound(what: String) = AccountException(Kind.NOT_FOUND, "$what not found")
        fun forbidden(message: String) = AccountException(Kind.FORBIDDEN, message)
        fun conflict(message: String) = AccountException(Kind.CONFLICT, message)
        fun invalid(message: String) = AccountException(Kind.INVALID, message)
    }
}
