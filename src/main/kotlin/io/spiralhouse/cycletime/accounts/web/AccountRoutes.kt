package io.spiralhouse.cycletime.accounts.web

import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.spiralhouse.cycletime.accounts.AccountException
import io.spiralhouse.cycletime.accounts.AccountService
import io.spiralhouse.cycletime.accounts.CredentialService
import io.spiralhouse.cycletime.accounts.Role
import io.spiralhouse.cycletime.accounts.TeamModeConfig
import kotlinx.html.FormMethod
import kotlinx.html.button
import kotlinx.html.form
import kotlinx.html.p
import kotlinx.html.strong

private fun ApplicationCall.id(name: String): String = parameters[name].orEmpty()

private fun parseRole(value: String?): Role = Role.parse(value) ?: throw AccountException.invalid("Unknown role")

fun Route.accountRoutes(
    config: TeamModeConfig,
    accounts: AccountService,
    credentials: CredentialService,
    auth: WebAuth
) {
    suspend fun showTeam(call: ApplicationCall, signedIn: SignedIn, teamId: String, link: String? = null) {
        val membership = accounts.membership(signedIn.user.id, teamId)
        val invitations = if (membership.role == Role.MEMBER) {
            emptyList()
        } else {
            accounts.pendingInvitations(signedIn.user.id, teamId)
        }
        val members = accounts.members(signedIn.user.id, teamId)
        call.respondPage(teamPage(signedIn, membership, members, invitations, link))
    }

    suspend fun showTokens(call: ApplicationCall, signedIn: SignedIn, teamId: String, secret: String? = null) {
        val user = signedIn.user.id
        call.respondPage(
            tokensPage(
                signedIn, accounts.membership(user, teamId), credentials.tokens(user, teamId),
                accounts.members(user, teamId), config.mcpResource, secret
            )
        )
    }

    get("/account") {
        val signedIn = auth.requireSignedIn(call) ?: return@get
        val user = signedIn.user.id
        call.respondPage(accountPage(signedIn, accounts.teamsOf(user), accounts.canCreateTeam(user)))
    }

    post("/teams") {
        call.handlingAccountErrors {
            val (signedIn, fields) = auth.form(call)
            val team = accounts.createTeam(signedIn.user.id, fields["name"].orEmpty())
            val next = fields["return_to"]?.let(WebAuth::safeReturnTo) ?: "/teams/${team.id}"
            call.seeOther(next)
        }
    }

    get("/teams/{teamId}") {
        val signedIn = auth.requireSignedIn(call) ?: return@get
        call.handlingAccountErrors { showTeam(call, signedIn, call.id("teamId")) }
    }

    post("/teams/{teamId}/invitations") {
        call.handlingAccountErrors {
            val (signedIn, fields) = auth.form(call)
            val teamId = call.id("teamId")
            val (_, token) = accounts.invite(signedIn.user.id, teamId, parseRole(fields["role"]))
            showTeam(call, signedIn, teamId, "${config.baseUrl}/invite/$token")
        }
    }

    post("/teams/{teamId}/invitations/{invitationId}/revoke") {
        call.handlingAccountErrors {
            val (signedIn, _) = auth.form(call)
            accounts.revokeInvitation(signedIn.user.id, call.id("teamId"), call.id("invitationId"))
            call.seeOther("/teams/${call.id("teamId")}")
        }
    }

    post("/teams/{teamId}/members/{userId}/role") {
        call.handlingAccountErrors {
            val (signedIn, fields) = auth.form(call)
            accounts.changeRole(signedIn.user.id, call.id("teamId"), call.id("userId"), parseRole(fields["role"]))
            call.seeOther("/teams/${call.id("teamId")}")
        }
    }

    post("/teams/{teamId}/members/{userId}/remove") {
        call.handlingAccountErrors {
            val (signedIn, _) = auth.form(call)
            accounts.removeMember(signedIn.user.id, call.id("teamId"), call.id("userId"))
            val left = call.id("userId") == signedIn.user.id
            call.seeOther(if (left) "/account" else "/teams/${call.id("teamId")}")
        }
    }

    get("/teams/{teamId}/tokens") {
        val signedIn = auth.requireSignedIn(call) ?: return@get
        call.handlingAccountErrors { showTokens(call, signedIn, call.id("teamId")) }
    }

    post("/teams/{teamId}/tokens") {
        call.handlingAccountErrors {
            val (signedIn, fields) = auth.form(call)
            val teamId = call.id("teamId")
            val days = fields["days"]?.toIntOrNull() ?: throw AccountException.invalid("Choose a lifetime")
            val (_, secret) = credentials.createToken(signedIn.user.id, teamId, fields["name"].orEmpty(), days)
            showTokens(call, signedIn, teamId, secret)
        }
    }

    post("/teams/{teamId}/tokens/{tokenId}/revoke") {
        call.handlingAccountErrors {
            val (signedIn, _) = auth.form(call)
            credentials.revokeToken(signedIn.user.id, call.id("teamId"), call.id("tokenId"))
            call.seeOther("/teams/${call.id("teamId")}/tokens")
        }
    }

    get("/teams/{teamId}/activity") {
        val signedIn = auth.requireSignedIn(call) ?: return@get
        call.handlingAccountErrors {
            val user = signedIn.user.id
            val teamId = call.id("teamId")
            call.respondPage(
                activityPage(
                    signedIn, accounts.membership(user, teamId), accounts.auditLog(user, teamId),
                    accounts.members(user, teamId), accounts.auditCount(user, teamId)
                )
            )
        }
    }

    invitationRoutes(accounts, auth)
}

private fun Route.invitationRoutes(accounts: AccountService, auth: WebAuth) {
    get("/invite/{token}") {
        val signedIn = auth.requireSignedIn(call) ?: return@get
        call.handlingAccountErrors {
            val offer = accounts.previewInvitation(call.id("token"))
            call.respondPage(
                page("Join ${offer.team.name}", signedIn.user.login) {
                    p {
                        +"You are invited to join "
                        strong { +offer.team.name }
                        +" as ${offer.role.wire}."
                    }
                    form(action = "/invite/${call.id("token")}", method = FormMethod.post) {
                        csrf(signedIn.csrf)
                        button { +"Join team" }
                    }
                }
            )
        }
    }

    post("/invite/{token}") {
        call.handlingAccountErrors {
            val (signedIn, _) = auth.form(call)
            val team = accounts.acceptInvitation(signedIn.user.id, call.id("token"))
            call.seeOther("/teams/${team.id}")
        }
    }
}
