package org.hirmos.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import org.hirmos.android.network.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

private val Arrow = outline("OpenAccountSection") {
    moveTo(9f, 5f); lineTo(16f, 12f); lineTo(9f, 19f)
}
private val Devices = outline("Devices") {
    moveTo(12f, 16f); lineTo(3f, 16f); lineTo(3f, 4f); lineTo(20f, 4f); lineTo(20f, 7f)
    moveTo(7f, 20f); lineTo(12f, 20f); moveTo(10f, 16f); lineTo(10f, 20f)
    moveTo(15f, 10f); lineTo(22f, 10f); lineTo(22f, 21f); lineTo(15f, 21f); close()
    moveTo(18f, 18f); lineTo(19f, 18f)
}
private val Listens = outline("ListenHistory") {
    moveTo(3f, 10f); lineTo(3f, 14f); moveTo(7.5f, 6f); lineTo(7.5f, 18f)
    moveTo(12f, 3f); lineTo(12f, 21f); moveTo(16.5f, 8f); lineTo(16.5f, 16f)
    moveTo(21f, 10f); lineTo(21f, 14f)
}
private val Lock = outline("AccountLock") {
    moveTo(5f, 10f); lineTo(19f, 10f); lineTo(19f, 21f); lineTo(5f, 21f); close()
    moveTo(8f, 10f); lineTo(8f, 7f); arcToRelative(4f, 4f, 0f, false, true, 8f, 0f); lineTo(16f, 10f)
    moveTo(12f, 14f); lineTo(12f, 17f)
}
private val RefreshSettings = outline("RefreshSettings") {
    moveTo(20f, 9f); arcToRelative(8.5f, 8.5f, 0f, true, false, 0f, 6f)
    moveTo(20f, 4f); lineTo(20f, 9f); lineTo(15f, 9f)
}

@Composable
internal fun AccountMenuEntry(name: String, server: String, enabled: Boolean, open: () -> Unit) {
    Row(Modifier.widthIn(max = 264.dp).fillMaxWidth().heightIn(min = 48.dp)
        .clickable(enabled = enabled, role = Role.Button, onClickLabel = "Abrir Mi cuenta", onClick = open)
        .padding(start = 16.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Eyebrow("MI CUENTA")
            Text(name, color = TextColor, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(server, color = Muted, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        Icon(Arrow, null, tint = Amber, modifier = Modifier.size(22.dp))
    }
}

private fun AccountSection.title() = when (this) {
    AccountSection.OVERVIEW -> "Mi cuenta"
    AccountSection.SESSIONS -> "Sesiones abiertas"
    AccountSection.LISTENING -> "ListenBrainz"
    AccountSection.PASSWORD -> "Contraseña"
}

private val date = DateTimeFormatter.ofPattern("dd/MM/yyyy\u00a0HH:mm", Locale.ROOT)
internal fun accountDate(time: Long): String = date.format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault()))

@Composable
internal fun AccountScreen(panel: AccountPanel, account: Account, server: String, actions: AccountActions,
    online: Boolean, busy: Boolean, reading: Boolean, remaining: Long) {
    val writing = busy && !reading
    val section = panel.section
    val cooldown = maxOf(remaining, retryCountdown(panel.retryAt))
    val allowed = online && !busy && cooldown == 0L
    // Keep typed secrets out of saved instance state and drop them on close, rotation or submission.
    val inputs = remember(section, account.id, server, panel.listening?.username, panel.listening?.enabledAt) {
        AccountInputs()
    }
    DisposableEffect(inputs) { onDispose { inputs.clear() } }
    val sensitive by remember(inputs) { derivedStateOf { inputs.filled } }
    val back = { if (!writing) actions.back() }
    Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false,
        dismissOnClickOutside = false, dismissOnBackPress = !writing, decorFitsSystemWindows = false,
        securePolicy = if (sensitive) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit)) {
        Surface(Modifier.fillMaxSize(), color = Background) {
            Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 600.dp).fillMaxSize()) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 60.dp).padding(horizontal = 6.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = back, enabled = !writing) { Icon(Back, "Volver") }
                        Text(section.title(), Modifier.weight(1f).padding(horizontal = 6.dp).semantics { heading() },
                            fontWeight = FontWeight.Bold, fontSize = 20.sp, lineHeight = 25.sp)
                        if (section == AccountSection.SESSIONS || section == AccountSection.LISTENING) {
                            IconButton(onClick = { actions.refresh(panel) }, enabled = allowed) {
                                Icon(RefreshSettings, "Actualizar", tint = if (allowed) Amber else Muted)
                            }
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(4.dp)) {
                        HorizontalDivider(color = Line)
                        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    }
                    key(section) {
                        val banner: @Composable () -> Unit = {
                            if (!online) AccountMessage("Sin conexión a Hirmos. Vuelve a conectar para gestionar tu cuenta.")
                            if (cooldown > 0) AccountMessage("Podrás volver a intentarlo en $cooldown s.")
                            panel.error?.let { AccountMessage(it, error = true) }
                            panel.notice?.let { AccountMessage(it) }
                        }
                        when (section) {
                            AccountSection.OVERVIEW -> AccountOverview(account, server, !busy, if (online) null else banner) {
                                actions.visit(it, online && cooldown == 0L)
                            }
                            AccountSection.SESSIONS -> Sessions(panel, actions, allowed, busy, banner)
                            AccountSection.LISTENING, AccountSection.PASSWORD ->
                                AccountForm(panel, inputs, actions, allowed, busy, banner)
                        }
                    }
                }
            }
        }
    }
}

internal val bodyPadding = PaddingValues(horizontal = 18.dp, vertical = 20.dp)

@Composable
internal fun AccountCard(content: @Composable ColumnScope.() -> Unit) {
    Surface(modifier = Modifier.fillMaxWidth(), color = SurfaceColor, shape = RoundedCornerShape(16.dp)) {
        Column(content = content)
    }
}

@Composable
private fun AccountOverview(account: Account, server: String, enabled: Boolean, banner: (@Composable () -> Unit)?,
    visit: (AccountSection) -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth >= 540.dp && maxHeight < 400.dp
        val profile: @Composable ColumnScope.() -> Unit = {
            Text(account.name, fontWeight = FontWeight.Bold, fontSize = 24.sp, lineHeight = 30.sp)
            Text(account.email, Modifier.padding(top = 5.dp), color = Muted)
            Text(server, Modifier.padding(top = 3.dp), fontSize = 13.sp, color = Muted)
            if (banner != null) {
                Spacer(Modifier.height(14.dp))
                banner()
            }
        }
        val sections: @Composable () -> Unit = {
            AccountCard {
                AccountLink(AccountSection.SESSIONS, Devices, "Ver y cerrar sesiones", enabled, wide, visit)
                HorizontalDivider(color = Line)
                AccountLink(AccountSection.LISTENING, Listens, "Conexión y envíos de escuchas", enabled, wide, visit)
                HorizontalDivider(color = Line)
                AccountLink(AccountSection.PASSWORD, Lock, "Cambiar contraseña", enabled, wide, visit)
            }
        }
        val body = Modifier.fillMaxSize().verticalScroll(rememberScrollState())
        if (wide) {
            Row(body.padding(horizontal = 18.dp, vertical = 12.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Column(Modifier.weight(.38f), content = profile)
                Box(Modifier.weight(.62f)) { sections() }
            }
        } else {
            Column(body.padding(bodyPadding), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Column(content = profile)
                sections()
            }
        }
    }
}

@Composable
private fun AccountLink(section: AccountSection, icon: ImageVector, subtitle: String, enabled: Boolean, compact: Boolean,
    visit: (AccountSection) -> Unit) {
    val inset = if (compact) 11.dp else 18.dp
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = enabled, role = Role.Button) { visit(section) }
        .padding(start = 14.dp, end = 10.dp, top = inset, bottom = inset),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Icon(icon, null, tint = Amber)
        Column(Modifier.weight(1f)) {
            Text(section.title(), fontWeight = FontWeight.SemiBold, fontSize = 17.sp, lineHeight = 21.sp)
            Text(subtitle, Modifier.padding(top = 3.dp), color = Muted, fontSize = 14.sp, lineHeight = 19.sp)
        }
        Icon(Arrow, null, tint = Muted, modifier = Modifier.size(18.dp))
    }
}

@Composable
internal fun AccountMessage(message: String, error: Boolean = false) {
    Text(message, Modifier.fillMaxWidth().padding(bottom = 8.dp)
        .background(SurfaceRaised, RoundedCornerShape(12.dp)).padding(14.dp)
        .semantics { liveRegion = LiveRegionMode.Polite },
        color = if (error) MaterialTheme.colorScheme.error else Amber,
        fontSize = 15.sp, lineHeight = 21.sp)
}

@Composable
internal fun AccountConfirm(title: String, message: String, action: String, allowed: Boolean,
    dismiss: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, containerColor = SurfaceRaised,
        text = {
            // Let both strings scroll together on a short screen. Actions stay within reach.
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(title, Modifier.semantics { heading() }, color = MaterialTheme.colorScheme.onSurface,
                    fontSize = 21.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold)
                Text(message, lineHeight = 21.sp)
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancelar") } },
        confirmButton = { TextButton(enabled = allowed, onClick = confirm) { Text(action) } })
}

@Composable
private fun Sessions(panel: AccountPanel, actions: AccountActions, allowed: Boolean, busy: Boolean,
    banner: @Composable () -> Unit) {
    var target by remember(panel) { mutableStateOf<CloseSessions?>(null) }
    val page = panel.sessions
    val active = allowed && !panel.refreshRequired
    val list = rememberLazyListState()
    LaunchedEffect(panel.notice, panel.error) {
        if (panel.notice != null || panel.error != null) list.scrollToItem(0)
    }
    LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = bodyPadding,
        verticalArrangement = Arrangement.spacedBy(14.dp)) {
        item {
            banner()
            Text("La actividad es aproximada. Un navegador puede agrupar varias pestañas.",
                color = Muted, fontSize = 14.sp, lineHeight = 20.sp)
        }
        if (page == null && !busy || panel.refreshRequired) {
            item { OutlinedButton(onClick = { actions.refresh(panel) }, enabled = allowed,
                modifier = Modifier.fillMaxWidth()) { Text("Actualizar sesiones") } }
        }
        if (page != null) {
            if (page.sessions.isEmpty()) item { Text("No aparecen sesiones abiertas en esta consulta.") }
            items(page.sessions, key = { it.id }) { session ->
                AccountCard {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        if (session.current) Eyebrow("ESTA SESIÓN", maxLines = 2)
                        Text(session.client, fontSize = 18.sp, lineHeight = 23.sp, fontWeight = FontWeight.Bold)
                        Text("Última actividad · ${accountDate(session.seen)}", fontSize = 14.sp)
                        Text("Inicio · ${accountDate(session.started)}", color = Muted, fontSize = 14.sp)
                        Text("Vence · ${accountDate(session.expires)}", color = Muted, fontSize = 14.sp)
                        OutlinedButton(onClick = { target = CloseSessions.One(session) }, enabled = active,
                            modifier = Modifier.fillMaxWidth().padding(top = 5.dp).semantics {
                                contentDescription = if (session.current) "Salir aquí" else
                                    "Cerrar sesión de ${session.client} iniciada el ${accountDate(session.started)}"
                            }) { Text(if (session.current) "Salir aquí" else "Cerrar sesión") }
                    }
                }
            }
            if (page.hasMore) item {
                if (page.next <= 10000) OutlinedButton(onClick = { actions.refresh(panel, true) },
                    enabled = active, modifier = Modifier.fillMaxWidth()) { Text("Ver más sesiones") }
                else Text("Se alcanzó el límite de consulta.", color = Muted)
            }
            if (page.sessions.isNotEmpty()) item {
                Text("Cerrar sesiones conserva tu biblioteca, historial, cola y descargas.", color = Muted)
                if (page.sessions.any { !it.current } || page.hasMore)
                    OutlinedButton(onClick = { target = CloseSessions.Others }, enabled = active,
                        modifier = Modifier.fillMaxWidth().padding(top = 12.dp)) { Text("Cerrar las demás") }
                TextButton(onClick = { target = CloseSessions.All }, enabled = active, modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                    Text("Cerrar todas, incluida esta")
                }
            }
        }
    }
    target?.let { selected ->
        val self = selected is CloseSessions.One && selected.session.current
        val title = when (selected) {
            is CloseSessions.One -> if (self) "¿Salir de Hirmos aquí?" else "¿Cerrar esta sesión?"
            CloseSessions.Others -> "¿Cerrar las demás sesiones?"
            CloseSessions.All -> "¿Cerrar todas las sesiones?"
        }
        val effect = when (selected) {
            is CloseSessions.One -> if (self) "El acceso online terminará en este dispositivo." else
                "Se cerrará el acceso de ${selected.session.client} iniciado el ${accountDate(selected.session.started)}."
            CloseSessions.Others -> "Esta sesión seguirá abierta. Tendrás que volver a entrar en los demás dispositivos."
            CloseSessions.All -> "El acceso online terminará en todos los dispositivos, incluido este."
        }
        AccountConfirm(title, "$effect Al cerrar la sesión, se detiene la reproducción online. Las descargas se conservan.",
            if (self) "Salir aquí" else "Confirmar cierre", active, { target = null }) {
            target = null
            actions.close(panel, selected)
        }
    }
}
