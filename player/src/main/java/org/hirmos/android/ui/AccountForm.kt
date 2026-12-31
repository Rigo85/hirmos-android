package org.hirmos.android.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.TextObfuscationMode
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.editableText
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.hirmos.android.network.*

internal class AccountInputs {
    val current = TextFieldState()
    val replacement = TextFieldState()
    val repeated = TextFieldState()
    val token = TextFieldState()
    private val fields = listOf(current, replacement, repeated, token)
    val filled get() = fields.any { it.text.isNotEmpty() }
    fun clear() {
        for (field in fields) if (field.text.isNotEmpty()) field.edit { replace(0, length, "") }
    }
}

private enum class Confirm { PASSWORD, DISCONNECT, RETRY }

// Keep text entry, selection and accessibility actions. Only expose the displayed mask
// as editable text. Some Android versions otherwise report the clear text for a hidden field.
internal fun Modifier.maskedValue(field: TextFieldState) = semantics {
    editableText = AnnotatedString("•".repeat(field.text.length))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Secret(label: String, field: TextFieldState, enabled: Boolean) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, fontWeight = FontWeight.Medium)
        OutlinedSecureTextField(state = field, enabled = enabled, textObfuscationMode = TextObfuscationMode.Hidden,
            modifier = Modifier.fillMaxWidth().maskedValue(field).semantics { contentDescription = label })
    }
}

@Composable
internal fun AccountForm(panel: AccountPanel, inputs: AccountInputs, actions: AccountActions, allowed: Boolean,
    busy: Boolean, banner: @Composable () -> Unit) {
    val active = allowed && !panel.refreshRequired
    val scroll = rememberScrollState()
    val focus = LocalFocusManager.current
    var confirmation by remember(panel) { mutableStateOf<Confirm?>(null) }
    LaunchedEffect(panel) {
        if (panel.error != null || panel.notice != null) scroll.scrollTo(0)
    }
    Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(bodyPadding),
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        banner()
        if (panel.section == AccountSection.PASSWORD) {
            Text("Cambiar contraseña", fontSize = 21.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold)
            Text("Usa de 12 a 1024 caracteres. Este dispositivo conservará el acceso y las demás sesiones se cerrarán.",
                color = Muted)
            Secret("Contraseña actual", inputs.current, !busy)
            Secret("Nueva contraseña", inputs.replacement, !busy)
            Secret("Repite la nueva contraseña", inputs.repeated, !busy)
            val current = inputs.current.text
            val replacement = inputs.replacement.text
            val repeat = inputs.repeated.text
            val problem = when {
                current.length > 1024 -> "La contraseña actual supera los 1024 caracteres."
                replacement.isNotEmpty() && replacement.length !in 12..1024 -> "La nueva contraseña debe tener entre 12 y 1024 caracteres."
                repeat.isNotEmpty() && !repeat.contentEquals(replacement) -> "Las contraseñas nuevas no coinciden."
                else -> null
            }
            if (problem != null) Text(problem, color = MaterialTheme.colorScheme.error)
            Button(modifier = Modifier.fillMaxWidth(), onClick = {
                focus.clearFocus()
                confirmation = Confirm.PASSWORD
            }, enabled = active && problem == null && current.isNotEmpty() && replacement.isNotEmpty() && repeat.isNotEmpty()) {
                Text("Cambiar contraseña")
            }
        } else {
            val account = panel.listening
            if (account != null) {
                if (account.connected) ListeningStatus(account)
                else {
                    Text("Tus escuchas", fontSize = 22.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold)
                    Text("Vincular ListenBrainz es opcional. Solo afecta a tu usuario de Hirmos.", color = Muted)
                }
            }
            if ((account == null || panel.refreshRequired) && !busy) {
                OutlinedButton(onClick = { actions.refresh(panel) }, enabled = allowed, modifier = Modifier.fillMaxWidth()) {
                    Text("Actualizar estado")
                }
            } else if (account != null && !panel.refreshRequired) {
                if (account.held > 0) {
                    OutlinedButton(modifier = Modifier.fillMaxWidth(), enabled = active && !account.suspended,
                        onClick = { focus.clearFocus(); confirmation = Confirm.RETRY }) {
                        Text("Reintentar escuchas retenidas")
                    }
                }
                key(account.username, account.enabledAt) {
                    TokenForm(account, inputs.token, !busy, active) { token, consent ->
                        focus.clearFocus()
                        inputs.clear()
                        actions.link(panel, token, consent)
                    }
                }
                if (account.connected) {
                    HorizontalDivider(color = Line)
                    TextButton(modifier = Modifier.fillMaxWidth(), enabled = active,
                        colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        onClick = { focus.clearFocus(); confirmation = Confirm.DISCONNECT }) {
                        Text("Desvincular ListenBrainz")
                    }
                }
            }
        }
    }

    val dismiss = { confirmation = null }
    when (confirmation) {
        Confirm.PASSWORD -> AccountConfirm("¿Cambiar la contraseña?",
            "Se cerrarán las otras sesiones y la música podría pausarse. Las descargas se conservan.",
            "Confirmar cambio", active, dismiss) {
            val current = inputs.current.text.toString()
            val next = inputs.replacement.text.toString()
            val repeated = inputs.repeated.text.toString()
            dismiss()
            inputs.clear()
            actions.changePassword(panel, current, next, repeated)
        }
        Confirm.DISCONNECT -> AccountConfirm("¿Desvincular ListenBrainz?",
            "Se cancelarán los envíos pendientes de ${panel.listening?.username}. Un envío en curso podría terminar. " +
                "Las escuchas ya recibidas se conservan.",
            "Desvincular", active, dismiss) {
            dismiss()
            inputs.clear()
            actions.disconnect(panel)
        }
        Confirm.RETRY -> AccountConfirm("¿Reintentar las retenidas?",
            "Se prepararán hasta 500 envíos retenidos. Si ListenBrainz recibió una escucha sin confirmarla, podría aparecer duplicada.",
            "Reintentar", active, dismiss) {
            dismiss()
            inputs.clear()
            actions.retryHeld(panel)
        }
        null -> Unit
    }
}

@Composable
private fun TokenForm(account: ListeningAccount, field: TextFieldState, editable: Boolean, active: Boolean,
    submit: (String, Boolean) -> Unit) {
    val uri = LocalUriHandler.current
    var linkFailed by remember { mutableStateOf(false) }
    var consent by remember { mutableStateOf(false) }
    var renew by remember { mutableStateOf(false) }
    if (account.connected && !renew) {
        OutlinedButton(onClick = { renew = true }, modifier = Modifier.fillMaxWidth(), enabled = editable) {
            Text("Renovar token")
        }
        return
    }
    Text(if (account.connected) "Renueva el token de ${account.username} para conservar los envíos pendientes."
        else "Copia tu User Token desde los ajustes de ListenBrainz.",
        color = Muted)
    val url = "https://listenbrainz.org/settings/"
    TextButton(onClick = {
        linkFailed = try { uri.openUri(url); false } catch (_: IllegalArgumentException) { true }
    }, enabled = editable) { Text("Abrir ajustes de ListenBrainz ↗") }
    if (linkFailed) Text("Puedes copiarlo desde $url", color = Muted)
    Secret("User Token", field, editable)
    val valid = field.text.isNotEmpty() && validUserToken(field.text.toString())
    if (field.text.isNotEmpty() && !valid)
        Text("Comprueba que has copiado el token completo.", color = MaterialTheme.colorScheme.error)
    if (!account.connected) {
        Text("ListenBrainz recibirá artista, canción, álbum, duración, fecha y los identificadores de MusicBrainz disponibles. " +
            "Las escuchas pueden ser públicas. " +
            "El historial anterior queda fuera.", color = Muted, fontSize = 14.sp, lineHeight = 20.sp)
        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(value = consent, enabled = editable,
            role = Role.Checkbox, onValueChange = { consent = it }).padding(vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Checkbox(checked = consent, onCheckedChange = null, enabled = editable)
            Text("Enviar mis escuchas nuevas desde ahora, incluidas las que haga sin conexión. Se enviarán al recuperar la conexión.")
        }
    }
    Button(modifier = Modifier.fillMaxWidth(), enabled = active && valid && (account.connected || consent),
        onClick = {
            submit(field.text.toString(), consent)
            consent = false
            renew = false
        }) { Text(if (account.connected) "Guardar nuevo token" else "Vincular y activar") }
    if (account.connected) TextButton(onClick = {
        field.edit { replace(0, length, "") }
        renew = false
    }, enabled = editable) { Text("Cancelar renovación") }
}

@Composable
private fun ListeningStatus(account: ListeningAccount) {
    AccountCard {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Eyebrow(if (account.suspended) "ENVÍOS EN PAUSA" else "CUENTA VINCULADA", maxLines = 2)
            Text(account.username.orEmpty(), fontWeight = FontWeight.Bold, fontSize = 22.sp, lineHeight = 28.sp)
            account.enabledAt?.let { Text("Desde ${accountDate(it)}", fontSize = 14.sp, color = Muted) }
            HorizontalDivider(Modifier.padding(vertical = 6.dp), color = Line)
            ListeningCount("Aceptadas", account.sent)
            ListeningCount("Pendientes", account.pending)
            ListeningCount("Retenidas", account.held)
        }
    }
    if (account.suspended)
        AccountMessage("Renueva el token para reanudar los envíos. Las escuchas nuevas siguen guardándose.")
    account.problem?.let { Text(it, color = Amber) }
    account.oldest?.let { Text("Sin enviar desde ${accountDate(it)}", color = Muted) }
    if (account.uncertain > 0) Text("Sin respuesta confirmada · ${account.uncertain}", color = Muted)
    if (account.held > 0) Text("Las retenidas se guardan para que puedas reintentar el envío.", color = Muted)
    Text("ListenBrainz puede tardar en mostrar las escuchas aceptadas.", color = Muted,
        fontSize = 14.sp, lineHeight = 20.sp)
}

@Composable
private fun ListeningCount(label: String, value: Int) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Text(value.toString(), fontWeight = FontWeight.Bold)
    }
}
