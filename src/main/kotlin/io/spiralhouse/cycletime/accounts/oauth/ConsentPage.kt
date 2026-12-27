package io.spiralhouse.cycletime.accounts.oauth

import io.spiralhouse.cycletime.accounts.TeamMembership
import io.spiralhouse.cycletime.accounts.web.SignedIn
import io.spiralhouse.cycletime.accounts.web.createTeamForm
import io.spiralhouse.cycletime.accounts.web.csrf
import io.spiralhouse.cycletime.accounts.web.notice
import io.spiralhouse.cycletime.accounts.web.page
import kotlinx.html.FormMethod
import kotlinx.html.InputType
import kotlinx.html.button
import kotlinx.html.fieldSet
import kotlinx.html.form
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.legend
import kotlinx.html.p
import kotlinx.html.strong
import java.net.URI

internal fun errorPage(message: String): String = page("Sign-in request refused") {
    notice(message, warn = true)
}

internal fun consentPage(
    signedIn: SignedIn,
    client: OAuthClient,
    redirectUri: String,
    teams: List<TeamMembership>,
    hidden: List<Pair<String, String>>,
    returnTo: String,
    mayCreateTeam: Boolean
): String = page("Connect ${client.name}", signedIn.user.login) {
    p {
        strong { +client.name }
        +" wants to use CycleTime as you. It will be able to read and change the projects and tasks "
        +"of the team you choose."
    }
    if (ClientDocuments.isDocumentUrl(client.clientId)) {
        p("muted") { +"Identity published by ${URI(client.clientId).host}." }
    } else {
        p("muted") { +"The app chose this name itself. CycleTime has not verified it." }
    }
    p {
        +"After you decide, your browser returns to "
        strong { +URI(redirectUri).authority }
        +"."
    }
    if (RedirectUris.isLoopback(redirectUri)) {
        notice("This returns to a program on your own computer. Continue only if you just started it.")
    }
    if (teams.isEmpty() && mayCreateTeam) {
        p { +"You need a team first." }
        createTeamForm(signedIn.csrf, returnTo)
    }
    form(action = "/oauth/authorize", method = FormMethod.post) {
        csrf(signedIn.csrf)
        hidden.forEach { (fieldName, fieldValue) ->
            input(type = InputType.hidden, name = fieldName) { value = fieldValue }
        }
        if (teams.isNotEmpty()) {
            fieldSet {
                legend { +"Team" }
                teams.forEachIndexed { index, membership ->
                    label {
                        input(type = InputType.radio, name = "team_id") {
                            value = membership.team.id
                            required = true
                            checked = index == 0
                        }
                        +" ${membership.team.name}"
                    }
                }
            }
            p {
                button {
                    name = "decision"
                    value = "approve"
                    +"Allow"
                }
                +" "
                button(classes = "quiet") {
                    name = "decision"
                    value = "deny"
                    +"Deny"
                }
            }
        } else {
            button(classes = "quiet") {
                name = "decision"
                value = "deny"
                +"Cancel"
            }
        }
    }
}
