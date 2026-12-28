package io.spiralhouse.cycletime.accounts.web

import io.spiralhouse.cycletime.accounts.ApiToken
import io.spiralhouse.cycletime.accounts.AuditEntry
import io.spiralhouse.cycletime.accounts.Invitation
import io.spiralhouse.cycletime.accounts.Member
import io.spiralhouse.cycletime.accounts.Role
import io.spiralhouse.cycletime.accounts.TeamMembership
import kotlinx.datetime.Instant
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.div
import kotlinx.html.form
import kotlinx.html.h2
import kotlinx.html.id
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.li
import kotlinx.html.nav
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.select
import kotlinx.html.span
import kotlinx.html.table
import kotlinx.html.tbody
import kotlinx.html.td
import kotlinx.html.th
import kotlinx.html.thead
import kotlinx.html.tr
import kotlinx.html.ul

private fun Instant.day() = toString().take(10)
private fun Instant.minute() = toString().take(16).replace('T', ' ') + " UTC"

/** A one-button form: the usual shape of an action on these pages. */
fun FlowContent.actionForm(path: String, csrf: String, label: String, style: String = "quiet") {
    form(action = path, method = FormMethod.post, classes = "inline") {
        csrf(csrf)
        button(classes = style) { +label }
    }
}

fun FlowContent.teamNav(teamId: String) {
    nav {
        attributes["aria-label"] = "Team"
        p {
            a(href = "/teams/$teamId") { +"Members" }
            +" | "
            a(href = "/teams/$teamId/tokens") { +"Access tokens" }
            +" | "
            a(href = "/teams/$teamId/billing") { +"Billing" }
            +" | "
            a(href = "/teams/$teamId/activity") { +"Activity" }
        }
    }
}

fun FlowContent.createTeamForm(csrf: String, returnTo: String? = null) {
    form(action = "/teams", method = FormMethod.post) {
        csrf(csrf)
        if (returnTo != null) input(type = InputType.hidden, name = "return_to") { value = returnTo }
        label {
            htmlFor = "team-name"
            +"Team name"
        }
        input(type = InputType.text, name = "name") {
            id = "team-name"
            required = true
            maxLength = "100"
        }
        +" "
        button { +"Create team" }
    }
}

fun accountPage(signedIn: SignedIn, teams: List<TeamMembership>, mayCreate: Boolean): String =
    page("Your teams", signedIn.user.login) {
        if (teams.isEmpty()) {
            p { +"You are not in a team yet. Open an invitation link you were sent to join one." }
        } else {
            ul {
                teams.forEach {
                    li {
                        a(href = "/teams/${it.team.id}") { +it.team.name }
                        span("muted") { +" (${it.role.wire})" }
                    }
                }
            }
        }
        if (mayCreate) {
            h2 { +"Create a team" }
            p("muted") { +"A new team starts with a 14-day trial. No card is needed." }
            createTeamForm(signedIn.csrf)
        }
        h2 { +"Sign out" }
        p {
            actionForm("/sign-out", signedIn.csrf, "Sign out")
            +" "
            actionForm("/sign-out-everywhere", signedIn.csrf, "Sign out everywhere", "danger")
        }
        p("muted") {
            +"Sign out everywhere ends every browser session and every agent that signed in through the browser. "
            +"Access tokens stay valid until you revoke them on the team's Access tokens page."
        }
    }

fun teamPage(
    signedIn: SignedIn,
    membership: TeamMembership,
    members: List<Member>,
    invitations: List<Invitation>,
    newInviteLink: String? = null
): String = page(membership.team.name, signedIn.user.login) {
    val team = "/teams/${membership.team.id}"
    val mine = membership.role
    teamNav(membership.team.id)
    if (newInviteLink != null) {
        div("box") {
            attributes["role"] = "status"
            p { +"Send this link to one person. It works once, expires in 7 days and is not shown again." }
            p("secret") { +newInviteLink }
        }
    }
    h2 { +"Members (${members.size})" }
    table {
        thead {
            tr {
                th { +"Person" }
                th { +"Role" }
                th { +"Joined" }
                th { +"Actions" }
            }
        }
        tbody {
            members.forEach { member ->
                val isSelf = member.user.id == signedIn.user.id
                tr {
                    td {
                        +member.user.displayName
                        span("muted") { +" @${member.user.login}" }
                    }
                    td {
                        if (mine.canManage(member.role)) {
                            form(action = "$team/members/${member.user.id}/role", method = FormMethod.post) {
                                csrf(signedIn.csrf)
                                select {
                                    name = "role"
                                    attributes["aria-label"] = "Role of ${member.user.login}"
                                    Role.entries.filter { mine.canManage(it) }.forEach { role ->
                                        option {
                                            value = role.wire
                                            selected = role == member.role
                                            +role.wire
                                        }
                                    }
                                }
                                +" "
                                button(classes = "quiet") { +"Change" }
                            }
                        } else {
                            +member.role.wire
                        }
                    }
                    td { +member.joinedAt.day() }
                    td {
                        if (isSelf || mine.canManage(member.role)) {
                            actionForm(
                                "$team/members/${member.user.id}/remove", signedIn.csrf,
                                if (isSelf) "Leave team" else "Remove", "danger"
                            )
                        }
                    }
                }
            }
        }
    }
    if (mine != Role.MEMBER) invitationSection(signedIn, team, mine, invitations)
}

private fun FlowContent.invitationSection(
    signedIn: SignedIn,
    team: String,
    mine: Role,
    invitations: List<Invitation>
) {
    h2 { +"Invite someone" }
    p("muted") { +"CycleTime sends no email. You get a link to pass on. Each member is one paid seat." }
    form(action = "$team/invitations", method = FormMethod.post) {
        csrf(signedIn.csrf)
        label {
            htmlFor = "invite-role"
            +"Role"
        }
        select {
            id = "invite-role"
            name = "role"
            listOf(Role.MEMBER, Role.ADMIN).filter { mine.canManage(it) }.forEach {
                option {
                    value = it.wire
                    +it.wire
                }
            }
        }
        +" "
        button { +"Create invitation link" }
    }
    if (invitations.isNotEmpty()) {
        h2 { +"Open invitations" }
        ul {
            invitations.forEach {
                li {
                    +"${it.role.wire}, expires ${it.expiresAt.minute()} "
                    actionForm("$team/invitations/${it.id}/revoke", signedIn.csrf, "Withdraw", "danger")
                }
            }
        }
    }
}

fun tokensPage(
    signedIn: SignedIn,
    membership: TeamMembership,
    tokens: List<ApiToken>,
    members: List<Member>,
    mcpUrl: String,
    newToken: String? = null
): String = page("Access tokens: ${membership.team.name}", signedIn.user.login) {
    val team = "/teams/${membership.team.id}"
    teamNav(membership.team.id)
    p { +"Claude Code can sign in through the browser, with no token:" }
    p("secret") { +"claude mcp add --transport http cycletime $mcpUrl" }
    p("muted") { +"Use a token for scripts and machines without a browser." }
    if (newToken != null) {
        div("box") {
            attributes["role"] = "status"
            p { +"Copy your new token now. It is not shown again." }
            p("secret") { +newToken }
            p { +"Send it as the header \"Authorization: Bearer <token>\"." }
        }
    }
    h2 { +"New token" }
    form(action = "$team/tokens", method = FormMethod.post) {
        csrf(signedIn.csrf)
        label {
            htmlFor = "token-name"
            +"Name"
        }
        input(type = InputType.text, name = "name") {
            id = "token-name"
            required = true
            maxLength = "100"
        }
        label {
            htmlFor = "token-days"
            +"Expires after"
        }
        select {
            id = "token-days"
            name = "days"
            listOf("30" to "30 days", "90" to "90 days", "365" to "1 year").forEach { (days, text) ->
                option {
                    value = days
                    selected = days == "90"
                    +text
                }
            }
        }
        +" "
        button { +"Create token" }
    }
    h2 { +"Tokens" }
    if (tokens.isEmpty()) {
        p("muted") { +"No tokens." }
    } else {
        val logins = members.associate { it.user.id to it.user.login }
        table {
            thead {
                tr {
                    th { +"Name" }
                    th { +"Owner" }
                    th { +"Expires" }
                    th { +"Last used" }
                    th { +"Actions" }
                }
            }
            tbody {
                tokens.forEach { token ->
                    tr {
                        td { +token.name }
                        td { +(logins[token.userId] ?: "former member") }
                        td { +(token.expiresAt?.day() ?: "never") }
                        td { +(token.lastUsedAt?.minute() ?: "never") }
                        td { actionForm("$team/tokens/${token.id}/revoke", signedIn.csrf, "Revoke", "danger") }
                    }
                }
            }
        }
    }
}

fun activityPage(
    signedIn: SignedIn,
    membership: TeamMembership,
    entries: List<AuditEntry>,
    members: List<Member>,
    total: Long
): String = page("Activity: ${membership.team.name}", signedIn.user.login) {
    teamNav(membership.team.id)
    if (total > entries.size) p { +"The ${entries.size} most recent of $total entries." }
    val logins = members.associate { it.user.id to it.user.login }
    table {
        thead {
            tr {
                th { +"When" }
                th { +"Who" }
                th { +"What" }
                th { +"Detail" }
            }
        }
        tbody {
            entries.forEach { entry ->
                tr {
                    td { +entry.at.minute() }
                    td { +(entry.actorId?.let { logins[it] ?: "former member" } ?: "system") }
                    td { +entry.action }
                    td { +logins.entries.fold(entry.detail) { text, (id, login) -> text.replace(id, "@$login") } }
                }
            }
        }
    }
}
