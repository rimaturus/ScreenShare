package com.rimaturus.screenshare

import android.Manifest
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.withResumed

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (Cast.service == null) AudioSender.restoreVolume(this) // se l'app era stata chiusa di colpo
        if (savedInstanceState == null) handleShare(intent)
        setContent {
            val colors = if (isSystemInDarkTheme()) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
            MaterialTheme(colors) { Surface(Modifier.fillMaxSize()) { Home() } }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    private fun handleShare(intent: Intent) {
        if (intent.action != Intent.ACTION_SEND) return
        val url = Regex("https?://\\S+").find(intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty())?.value ?: return
        val screen = Cast.service?.screen
        if (screen != null) screen.openUrl(url)
        else {
            Cast.pendingUrl = url
            if (Cast.state.value.phase == Phase.IDLE) Cast.setMode(Mode.ESTERNO)
        }
    }

    override fun onStart() {
        super.onStart()
        Cast.finder.start()
    }

    override fun onStop() {
        super.onStop()
        if (Cast.state.value.phase == Phase.IDLE) Cast.finder.stop()
    }
}

@Composable
private fun Home() {
    val context = LocalContext.current
    val state by Cast.state.collectAsStateWithLifecycle()
    var wanted by remember { mutableStateOf<Tv?>(null) }

    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        wanted?.let(Cast::connect)
    }
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        Cast.onConsent(it.resultCode, it.data)
    }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(state.phase) {
        if (state.phase == Phase.CONSENT) owner.lifecycle.withResumed {
            consent.launch(
                context.getSystemService(MediaProjectionManager::class.java)
                    .createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay()),
            )
        }
    }

    Column(
        Modifier.safeDrawingPadding().padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Text("ScreenShare", style = MaterialTheme.typography.headlineMedium)
        state.message?.let {
            Card(Modifier.fillMaxWidth()) { Text(it, Modifier.padding(16.dp)) }
        }
        when (state.phase) {
            Phase.IDLE -> Disconnected(state.mode) { tv ->
                wanted = tv
                permissions.launch(arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS))
            }
            Phase.LIVE -> Connected(state)
            else -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                CircularProgressIndicator()
                Text(
                    if (state.phase == Phase.RECONNECTING) "Mi ricollego a ${state.tv?.name}…" else "Mi collego a ${state.tv?.name}…",
                    Modifier.weight(1f),
                )
                TextButton({ Cast.stop() }) { Text("Annulla") }
            }
        }
    }
    if (state.phase == Phase.PIN) InputDialog(
        "PIN mostrato sulla TV", KeyboardType.Number, "Lo chiede la TV, solo la prima volta.", onDismiss = { Cast.stop() }, onConfirm = Cast::submitPin,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Disconnected(mode: Mode, connect: (Tv) -> Unit) {
    val context = LocalContext.current
    val tvs by Cast.finder.tvs.collectAsStateWithLifecycle()
    var forget by remember { mutableStateOf<Tv?>(null) }
    var manual by remember { mutableStateOf(false) }

    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        Mode.entries.forEachIndexed { i, m ->
            SegmentedButton(m == mode, { Cast.setMode(m) }, SegmentedButtonDefaults.itemShape(i, Mode.entries.size)) {
                Text(if (m == Mode.DUPLICA) "Duplica" else "Schermo esterno")
            }
        }
    }
    Text(
        if (mode == Mode.DUPLICA) "La TV mostra lo schermo del telefono, con qualsiasi app."
        else "La TV mostra browser, foto, video o PDF. Il telefono resta libero.",
        style = MaterialTheme.typography.bodyMedium,
    )
    Text("Tocca una TV per collegarti", style = MaterialTheme.typography.titleMedium)
    if (tvs.isEmpty()) Text("Cerco TV… Dev'essere accesa e sulla stessa rete Wi-Fi del telefono.")
    tvs.forEach { tv ->
        Card(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).combinedClickable(onLongClick = { forget = tv }) { connect(tv) }) {
            ListItem(
                headlineContent = { Text(tv.name) },
                supportingContent = { Text(if (tv.online) tv.ip else "${tv.ip} · non rilevata ora") },
            )
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton({ manual = true }) { Text("Aggiungi per IP") }
        TextButton({
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, Cast.logText())
            context.startActivity(Intent.createChooser(send, "Registro"))
        }) { Text("Condividi registro") }
    }

    if (manual) InputDialog("Indirizzo IP della TV", KeyboardType.Decimal, onDismiss = { manual = false }) { text ->
        manual = false
        val ip = text.trim().substringBefore(':')
        connect(Tv(ip, ip, ip, text.trim().substringAfter(':', "7000").toIntOrNull() ?: 7000))
    }
    forget?.let { tv ->
        AlertDialog(
            onDismissRequest = { forget = null },
            title = { Text("Dimenticare ${tv.name}?") },
            text = { Text("Al prossimo collegamento la TV mostrerà di nuovo un PIN.") },
            confirmButton = { TextButton({ Cast.forget(tv); forget = null }) { Text("Dimentica") } },
            dismissButton = { TextButton({ forget = null }) { Text("Annulla") } },
        )
    }
}

@Composable
private fun Connected(state: CastState) {
    val context = LocalContext.current
    Text("Collegato a ${state.tv?.name}", style = MaterialTheme.typography.titleMedium)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button({ blackOrAskPermission(context) }) { Text("Telefono nero") }
        OutlinedButton({ Cast.stop() }) { Text("Disconnetti") }
    }
    if (state.mode == Mode.DUPLICA) {
        val fill by Cast.autoFill.collectAsStateWithLifecycle()
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Video a schermo intero")
                Text("Riconosce i video nelle app, anche con il telefono in verticale, e li ingrandisce", style = MaterialTheme.typography.bodySmall)
            }
            Switch(fill, Cast::setAutoFill)
        }
        Text("Puoi uscire da qui e aprire qualsiasi app. «Telefono nero» è anche nella notifica.")
    } else {
        Remote()
    }
}

private fun blackOrAskPermission(context: Context) {
    if (Settings.canDrawOverlays(context)) Cast.service?.setBlack(true)
    else context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.fromParts("package", context.packageName, null)))
}

/** Telecomando dello schermo esterno. */
@Composable
private fun Remote() {
    val screen = Cast.service?.screen ?: return
    val context = LocalContext.current
    var address by remember { mutableStateOf("") }
    var typed by remember { mutableStateOf("") }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        screen.openFile(uri)?.let { android.widget.Toast.makeText(context, it, android.widget.Toast.LENGTH_LONG).show() }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({ screen.openUrl("https://www.youtube.com") }) { Text("YouTube") }
        FilledTonalButton({ files.launch(arrayOf("image/*", "video/*", "application/pdf")) }) { Text("Foto, video, PDF") }
    }
    OutlinedTextField(
        address, { address = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Indirizzo o ricerca") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Go),
        keyboardActions = KeyboardActions(onGo = { if (address.isNotBlank()) screen.openUrl(address) }),
    )
    Box(
        Modifier.fillMaxWidth().height(260.dp).clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .pointerInput(screen) {
                awaitEachGesture {
                    val first = awaitFirstDown()
                    first.consume()
                    var moved = 0f
                    var fingers = 1
                    while (true) {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        fingers = maxOf(fingers, pressed.size)
                        if (pressed.isEmpty()) break
                        val delta = pressed[0].position - pressed[0].previousPosition
                        event.changes.forEach { it.consume() }
                        moved += delta.getDistance()
                        if (fingers == 1) screen.moveCursor(delta.x * 1.5f, delta.y * 1.5f)
                        else screen.scroll(delta.y / 40)
                    }
                    if (moved < viewConfiguration.touchSlop && fingers == 1) screen.tap()
                }
            },
        contentAlignment = Alignment.Center,
    ) { Text("Touchpad · due dita per scorrere") }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilledTonalButton({ screen.goBack() }) { Text("Indietro") }
        FilledTonalButton({ screen.skip(-1) }) { Text("−") }
        FilledTonalButton({ screen.playPause() }) { Text("▶ ❚❚") }
        FilledTonalButton({ screen.skip(1) }) { Text("+") }
    }
    OutlinedTextField(
        typed, { typed = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Scrivi nel campo selezionato sulla TV") },
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
        keyboardActions = KeyboardActions(onSend = { screen.type(typed); screen.enter(); typed = "" }),
    )
}

@Composable
private fun InputDialog(title: String, keyboard: KeyboardType, hint: String? = null, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var text by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            OutlinedTextField(
                text, { text = it }, singleLine = true, supportingText = hint?.let { { Text(it) } },
                keyboardOptions = KeyboardOptions(keyboardType = keyboard, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (text.isNotBlank()) onConfirm(text) }),
            )
        },
        confirmButton = { TextButton({ onConfirm(text) }, enabled = text.isNotBlank()) { Text("OK") } },
        dismissButton = { TextButton(onDismiss) { Text("Annulla") } },
    )
}
