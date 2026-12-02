package mx.atlas.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

private val Bg = Color(0xFF04181C)
private val Panel = Color(0xFF08262B)
private val Line_ = Color(0xFF14424A)
private val Ink = Color(0xFFE4F3F1)
private val Mute = Color(0xFF8FB3B0)
private val Tq = Color(0xFF34E0CF)
private val Coral = Color(0xFFFF6B4F)

class MainActivity : ComponentActivity() {
    companion object { const val EXTRA_AFTER = "mx.atlas.app.AFTER" }

    private lateinit var listener: Listener

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        Speaker.init(this)
        listener = Listener(this)
        if (AtlasState.lines.value.isEmpty()) AtlasState.add(Line(false, saludo()))
        Reminders.schedule(this)
        // Si la escucha estaba encendida y el sistema la cerró, reanudarla al abrir la app.
        if (Prefs.ambientOn && !AmbientService.active.value && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            runCatching { AmbientService.start(this) }
        }
        lifecycleScope.launch { runCatching { Reminders.sync(this@MainActivity) } }
        if (intent?.action == Intent.ACTION_ASSIST || intent?.action == Intent.ACTION_VOICE_COMMAND) { pendingAfter = intent.getStringExtra(EXTRA_AFTER).orEmpty(); window.decorView.post { mic() } }
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Tq, background = Bg, surface = Panel, onSurface = Ink)) {
                AtlasScreen(
                    onSend = { handle(it) },
                    onMic = { mic() },
                    onStop = { stopAll() },
                )
            }
        }
    }

    private fun saludo(): String {
        val h = java.util.Calendar.getInstance(java.util.TimeZone.getDefault()).get(java.util.Calendar.HOUR_OF_DAY)
        return when {
            h < 6 -> "¿Desvelado otra vez, señor? Aquí estoy."
            h < 12 -> "Buenos días, señor. ¿Qué arreglamos hoy?"
            h < 19 -> "Buenas tardes, señor. Usted dirá."
            else -> "Buenas noches, señor. ¿Qué se le ofrece?"
        }
    }

    private fun stopAll() {
        listener.stop()
        Speaker.stop()
        AtlasAccessibilityService.instance?.stopGoal("Listo, me detengo.")
        AtlasState.phase.value = Phase.IDLE
    }

    private val partial = mutableStateOf("")
    private var pendingAfter = ""

    private fun mic() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 7); return
        }
        if (AtlasState.phase.value == Phase.LISTENING) { listener.stop(); return }
        Speaker.stop()
        AmbientService.instance?.hold()
        lifecycleScope.launch {
            AtlasState.phase.value = Phase.LISTENING
            val bt = Headset.acquire(this@MainActivity)
            if (bt) kotlinx.coroutines.delay(700) // el canal de los audífonos tarda un momento en abrir
            val heard = try { listener.listen { partial.value = it } } finally { if (bt) Headset.release(this@MainActivity) }
            partial.value = ""
            AtlasState.phase.value = Phase.IDLE
            if (!heard.isNullOrBlank()) handle(heard)
        }
    }

    private fun handle(text: String) {
        val after = pendingAfter
        pendingAfter = ""
        lifecycleScope.launch { Brain.handle(this@MainActivity, text, this@MainActivity, after) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == Intent.ACTION_ASSIST || intent.action == Intent.ACTION_VOICE_COMMAND) { pendingAfter = intent.getStringExtra(EXTRA_AFTER).orEmpty(); mic() }
    }

    @Deprecated("Deprecated in Java")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 8 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) AmbientService.start(this)
    }

    fun startAmbient() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 8); return
        }
        AmbientService.start(this)
    }

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    fun AtlasScreen(onSend: (String) -> Unit, onMic: () -> Unit, onStop: () -> Unit) {
        val ctx = LocalContext.current
        val lines by AtlasState.lines.collectAsState()
        val phase by AtlasState.phase.collectAsState()
        val agent by AtlasState.agentStatus.collectAsState()
        var input by remember { mutableStateOf("") }
        var showSettings by remember { mutableStateOf(Prefs.token.isBlank()) }
        var a11y by remember { mutableStateOf(AtlasAccessibilityService.isEnabled(ctx)) }
        var notifAccess by remember { mutableStateOf(Rules.listenerEnabled(ctx)) }
        var updateUrl by remember { mutableStateOf<String?>(null) }
        var geoOk by remember { mutableStateOf(Geo.hasFine(ctx) && Geo.hasBackground(ctx)) }
        val bgLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { geoOk = Geo.hasFine(ctx) && Geo.hasBackground(ctx) }
        val fineLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            if (Geo.hasFine(ctx)) bgLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        }
        val ambientOn by AmbientService.active.collectAsState()
        var askAmbient by remember { mutableStateOf(false) }
        val listState = rememberLazyListState()

        // Notificaciones + calendario, contactos y llamadas (para hacer tareas sin usar la pantalla), en una sola petición.
        val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {}
        LaunchedEffect(Unit) {
            val want = buildList {
                if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
                addAll(DirectActions.PERMISSIONS)
            }.filter { ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED }
            if (want.isNotEmpty()) permLauncher.launch(want.toTypedArray())
        }
        LaunchedEffect(Unit) {
            if (Prefs.token.isNotBlank()) {
                runCatching { Rules.refresh() }
                runCatching { Api.usage() }
                runCatching { Api.checkUpdate() }.getOrNull()?.let { (vc, _, url) ->
                    if (vc > BuildConfig.VERSION_CODE && url != null) updateUrl = url
                }
            }
        }
        LaunchedEffect(lines.size) { if (lines.isNotEmpty()) listState.animateScrollToItem(lines.size - 1) }
        // Re-check accessibility when returning to the app
        DisposableEffect(Unit) {
            val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
                if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                    a11y = AtlasAccessibilityService.isEnabled(ctx)
                    notifAccess = Rules.listenerEnabled(ctx)
                    geoOk = Geo.hasFine(ctx) && Geo.hasBackground(ctx)
                }
            }
            lifecycle.addObserver(obs)
            onDispose { lifecycle.removeObserver(obs) }
        }

        Column(
            Modifier.fillMaxSize().background(Bg).systemBarsPadding().imePadding()
        ) {
            // Header
            Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                val spend by AtlasState.spend.collectAsState()
                Column(Modifier.weight(1f)) {
                    Text("Atlas", color = Ink, fontSize = 28.sp, fontWeight = FontWeight.Bold)
                    spend?.let { (hoy, mes) ->
                        Text(
                            "API: hoy $" + String.format(java.util.Locale.US, "%.2f", hoy) + " · mes $" + String.format(java.util.Locale.US, "%.2f", mes) + " USD",
                            color = Mute, fontSize = 12.sp,
                            modifier = Modifier.clickable {
                                ctx.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://console.anthropic.com/settings/billing")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                            },
                        )
                    }
                }
                IconButton(onClick = { if (ambientOn) AmbientService.stop(ctx) else askAmbient = true }) {
                    Icon(Icons.Default.Hearing, if (ambientOn) "Dejar de escuchar" else "Modo escucha", tint = if (ambientOn) Coral else Mute)
                }
                IconButton(onClick = { Prefs.muted = !Prefs.muted; if (Prefs.muted) Speaker.stop() }) {
                    Icon(if (Prefs.muted) Icons.Default.VolumeOff else Icons.Default.VolumeUp, "Voz", tint = Mute)
                }
                IconButton(onClick = { showSettings = true }) { Icon(Icons.Default.Settings, "Ajustes", tint = Mute) }
            }

            updateUrl?.let { url ->
                Banner("Hay una versión nueva de Atlas", "Tóquela para descargarla e instalarla") {
                    ctx.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
            if (!a11y) Banner(
                "Atlas aún no puede usar su pantalla",
                "Actívelo en Accesibilidad → Atlas · usar la pantalla",
            ) { ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            if (!notifAccess) Banner(
                "Atlas aún no puede avisarle de notificaciones",
                "Actívelo en Acceso a notificaciones → Atlas",
            ) { Rules.openListenerSettings(ctx) }
            if (!geoOk) Banner(
                "Atlas aún no puede avisarle al llegar a un lugar",
                "Permita la ubicación \"todo el tiempo\"",
            ) {
                if (!Geo.hasFine(ctx)) fineLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                else bgLauncher.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
            }
            if (Prefs.token.isBlank()) Banner("Falta conectar con Supabase", "Ponga su token de Atlas en Ajustes") { showSettings = true }

            // Orb + estado
            Column(Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Orb(phase, Modifier.size(150.dp))
                Spacer(Modifier.height(8.dp))
                Text(
                    when (phase) {
                        Phase.IDLE -> "Listo, señor"
                        Phase.LISTENING -> partial.value.ifBlank { "Escuchando…" }
                        Phase.THINKING -> "Pensando…"
                        Phase.SPEAKING -> "Hablando"
                        Phase.ACTING -> agent ?: "Usando la pantalla…"
                    },
                    color = Ink, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 24.dp), maxLines = 2,
                )
            }

            // Conversación
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(vertical = 8.dp),
            ) {
                items(lines) { l -> Bubble(l) }
            }

            // Barra inferior
            Row(
                Modifier.fillMaxWidth().padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = input, onValueChange = { input = it },
                    placeholder = { Text("Escríbale a Atlas…", color = Mute) },
                    modifier = Modifier.weight(1f),
                    shape = RoundedCornerShape(16.dp),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { onSend(input); input = "" }),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Tq, unfocusedBorderColor = Line_, focusedTextColor = Ink, unfocusedTextColor = Ink, cursorColor = Tq,
                    ),
                    maxLines = 4,
                )
                if (input.isNotBlank()) {
                    FilledIconButton(onClick = { onSend(input); input = "" }, modifier = Modifier.size(52.dp),
                        colors = IconButtonDefaults.filledIconButtonColors(containerColor = Tq, contentColor = Bg)) {
                        Icon(Icons.AutoMirrored.Filled.Send, "Enviar")
                    }
                } else {
                    val busy = phase == Phase.THINKING || phase == Phase.SPEAKING || phase == Phase.ACTING
                    FilledIconButton(
                        onClick = { if (busy) onStop() else onMic() },
                        modifier = Modifier.size(64.dp),
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = if (phase == Phase.LISTENING || busy) Coral else Tq, contentColor = Bg,
                        ),
                    ) { Icon(if (busy) Icons.Default.Stop else Icons.Default.Mic, if (busy) "Detener" else "Hablar", Modifier.size(30.dp)) }
                }
            }
        }

        if (askAmbient) {
            AlertDialog(
                onDismissRequest = { askAmbient = false },
                containerColor = Panel,
                title = { Text("Modo escucha", color = Ink) },
                text = {
                    Text(
                        "Atlas transcribe en su celular lo que oye el micrófono y cada 10 minutos guarda en su memoria solo lo importante. " +
                            "No guarda audio. Verá un aviso fijo mientras escucha y puede apagarlo cuando quiera; se apaga solo con batería baja o a las 12 horas. " +
                            "Si hay otras personas, conviene que sepan que Atlas está escuchando.",
                        color = Mute,
                    )
                },
                confirmButton = { TextButton(onClick = { askAmbient = false; startAmbient() }) { Text("Encender") } },
                dismissButton = { TextButton(onClick = { askAmbient = false }) { Text("Cancelar", color = Mute) } },
            )
        }

        if (showSettings) {
            // Abierta completa para que todo Ajustes se pueda recorrer con el dedo.
            ModalBottomSheet(onDismissRequest = { showSettings = false }, containerColor = Panel,
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
                SettingsSheet(onClose = { showSettings = false })
            }
        }
    }

    @Composable
    private fun Banner(title: String, sub: String, onClick: () -> Unit) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
                .clip(RoundedCornerShape(14.dp)).background(Coral.copy(alpha = 0.16f))
                .border(1.dp, Coral.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
                .clickable(onClick = onClick).padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                Text(sub, color = Mute, fontSize = 13.sp)
            }
            Icon(Icons.Default.ChevronRight, null, tint = Ink)
        }
    }

    @Composable
    private fun Bubble(l: Line) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = if (l.fromMe) Alignment.End else Alignment.Start) {
            Box(
                Modifier.widthIn(max = 320.dp)
                    .clip(RoundedCornerShape(18.dp, 18.dp, if (l.fromMe) 4.dp else 18.dp, if (l.fromMe) 18.dp else 4.dp))
                    .background(if (l.fromMe) Ink else Panel)
                    .then(if (l.fromMe) Modifier else Modifier.border(1.dp, Line_, RoundedCornerShape(18.dp, 18.dp, 18.dp, 4.dp)))
                    .padding(horizontal = 14.dp, vertical = 10.dp)
            ) { Text(l.text, color = if (l.fromMe) Bg else Ink, fontSize = 16.sp, lineHeight = 22.sp) }
            l.note?.let { Text(it, color = Mute, fontSize = 12.sp, modifier = Modifier.padding(top = 3.dp, start = 6.dp, end = 6.dp)) }
        }
    }

    @Composable
    private fun SettingsSheet(onClose: () -> Unit) {
        val ctx = LocalContext.current
        val scope = rememberCoroutineScope()
        var token by remember { mutableStateOf(Prefs.token) }
        var mode by remember { mutableStateOf(Prefs.mode) }
        var voice by remember { mutableStateOf(Prefs.voice) }
        var voices by remember { mutableStateOf<List<Voice>>(emptyList()) }
        var voiceMsg by remember { mutableStateOf<String?>(null) }
        var rules by remember { mutableStateOf(Rules.cached()) }
        var rulesMsg by remember { mutableStateOf<String?>(null) }
        LaunchedEffect(Unit) {
            if (Prefs.token.isNotBlank()) runCatching { rules = Rules.refresh() }.onFailure { rulesMsg = it.message }
        }

        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
                .padding(horizontal = 20.dp).padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text("Ajustes", color = Ink, fontSize = 24.sp, fontWeight = FontWeight.Bold)

            Text("Token de Atlas", color = Ink, fontWeight = FontWeight.SemiBold)
            Text("La misma contraseña que guardó como ATLAS_APP_TOKEN en Supabase.", color = Mute, fontSize = 13.sp)
            OutlinedTextField(
                value = token, onValueChange = { token = it }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
                colors = OutlinedTextFieldDefaults.colors(focusedBorderColor = Tq, unfocusedBorderColor = Line_, focusedTextColor = Ink, unfocusedTextColor = Ink),
            )

            Text("Modo de pensamiento", color = Ink, fontWeight = FontWeight.SemiBold)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("auto" to "Auto", "rapido" to "Rápido", "profundo" to "Profundo").forEach { (k, label) ->
                    FilterChip(selected = mode == k, onClick = { mode = k }, label = { Text(label) })
                }
            }

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Voz de Atlas", color = Ink, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                TextButton(onClick = {
                    Prefs.token = token
                    voiceMsg = "Cargando voces…"
                    scope.launch {
                        voiceMsg = try { voices = Api.voices(); if (voices.isEmpty()) "No llegaron voces." else null } catch (e: Exception) { e.message }
                    }
                }) { Text("Cargar voces masculinas") }
            }
            voiceMsg?.let { Text(it, color = Mute, fontSize = 13.sp) }
            val current = voice.ifBlank { "el-ES-George" }
            Text(
                "Voz actual: " + current.substringAfter('-').substringAfter('-') +
                    if (voices.isEmpty()) "  ·  toque \"Cargar voces masculinas\" para ver más" else "  ·  toque ▶ para oír y \"Usar\" para elegir",
                color = Tq, fontSize = 13.sp,
            )
            voices.take(40).forEach { v ->
                val chosen = v.name == current
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                        .background(if (chosen) Tq.copy(alpha = 0.15f) else Color.Transparent)
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = {
                        // Oír sin elegir: usa esta voz solo para la muestra.
                        val prev = Prefs.voice
                        Prefs.voice = v.name
                        scope.launch {
                            Speaker.say(ctx, "Así sueno, señor. Imponente pero con estilo, ¿no cree?")
                            if (Prefs.voice == v.name && v.name != voice) Prefs.voice = prev
                        }
                    }) { Text("▶") }
                    Column(Modifier.weight(1f)) {
                        Text(v.name.substringAfter('-').substringAfter('-'), color = Ink, fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal)
                        Text(v.tier, color = Mute, fontSize = 12.sp)
                    }
                    if (chosen) Text("✓ En uso", color = Tq, fontSize = 13.sp, modifier = Modifier.padding(end = 8.dp))
                    else Button(onClick = { voice = v.name; Prefs.voice = v.name; voiceMsg = "Listo: Atlas ahora habla con ${v.name.substringAfter('-').substringAfter('-')}." }) { Text("Usar") }
                }
            }

            Text("Modelos que usa Atlas", color = Ink, fontWeight = FontWeight.SemiBold)
            Text(
                "Lee: Claude Haiku 5.5 clasifica cada mensaje (no contesta).\n" +
                    "Interpreta y contesta: Sonnet 5.5; Opus 5.5 si es difícil. Rápido = Sonnet directo. Profundo = Opus.\n" +
                    "Usar la pantalla: Sonnet 5.5; Opus 5.5 si la tarea es compleja o se atora.\n" +
                    "Modo escucha: Haiku 5.5 resume lo importante.\n" +
                    "Debajo de cada respuesta verá qué modelo contestó.",
                color = Mute, fontSize = 13.sp,
            )

            Text("Avisos importantes", color = Ink, fontWeight = FontWeight.SemiBold)
            Text(
                "Atlas solo le avisa de las notificaciones que cumplan estas reglas. Para agregar una, dígale por ejemplo: \"avísame cuando me escriba mi mamá\".",
                color = Mute, fontSize = 13.sp,
            )
            rulesMsg?.let { Text(it, color = Coral, fontSize = 13.sp) }
            if (rules.isEmpty()) Text("Sin reglas todavía.", color = Mute, fontSize = 13.sp)
            rules.forEach { r ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).border(1.dp, Line_, RoundedCornerShape(12.dp))
                        .padding(start = 12.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(r.nombre, color = Ink, fontSize = 15.sp)
                        val detalle = listOfNotNull(
                            r.apps.takeIf { it.isNotEmpty() }?.joinToString(", "),
                            r.palabras.takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = "con: "),
                        ).joinToString(" · ")
                        if (detalle.isNotBlank()) Text(detalle, color = Mute, fontSize = 12.sp)
                    }
                    IconButton(onClick = {
                        scope.launch { runCatching { rules = Rules.delete(r) }.onFailure { rulesMsg = it.message } }
                    }) { Icon(Icons.Default.Close, "Quitar regla", tint = Mute) }
                }
            }
            var btOn by remember { mutableStateOf(Prefs.headsetMic) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Escuchar por los audífonos", color = Ink, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (Headset.connected(ctx)) "Audífonos Bluetooth conectados: Atlas lo oye por su micrófono. Mientras escucha, la música baja a calidad de llamada."
                        else "Cuando conecte audífonos Bluetooth, Atlas lo oirá por su micrófono.",
                        color = Mute, fontSize = 13.sp,
                    )
                }
                Switch(checked = btOn, onCheckedChange = { btOn = it; Prefs.headsetMic = it })
            }
            var convo by remember { mutableStateOf(Prefs.convoSeconds) }
            Text("Modo conversación", color = Ink, fontWeight = FontWeight.SemiBold)
            Text(
                "Después de cada respuesta, Atlas lo sigue oyendo unos segundos para que conteste sin decir \"Atlas\". Suena un tono suave y la notificación dice \"Te escucho…\". Necesita la escucha encendida.",
                color = Mute, fontSize = 13.sp,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0 to "Apagado", 5 to "5 s", 8 to "8 s", 12 to "12 s").forEach { (k, label) ->
                    FilterChip(selected = convo == k, onClick = { convo = k; Prefs.convoSeconds = k }, label = { Text(label) })
                }
            }
            var schedOn by remember { mutableStateOf(Prefs.ambientSchedule) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Escucha solo de 7 a. m. a 12 de la noche", color = Ink, fontWeight = FontWeight.SemiBold)
                    Text(
                        if (schedOn) "Fuera de ese horario la escucha se pausa sola y vuelve a las 7."
                        else "La escucha sigue encendida hasta que usted la apague (se pausa si la batería baja de 15 %).",
                        color = Mute, fontSize = 13.sp,
                    )
                }
                Switch(checked = schedOn, onCheckedChange = { schedOn = it; Prefs.ambientSchedule = it })
            }
            var curtainOn by remember { mutableStateOf(Prefs.curtain) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Cortina al usar la pantalla", color = Ink, fontWeight = FontWeight.SemiBold)
                    Text("Tapa la pantalla mientras Atlas trabaja por debajo.", color = Mute, fontSize = 13.sp)
                }
                Switch(checked = curtainOn, onCheckedChange = { curtainOn = it; Prefs.curtain = it })
            }

            Text("Activar por voz", color = Ink, fontWeight = FontWeight.SemiBold)
            Text(
                "Con el modo escucha prendido diga \"Oye Atlas\" o \"Atlas\" y su orden. Para abrirlo con el botón lateral o manteniendo presionado el botón de sus audífonos, elija Atlas como asistente digital.",
                color = Mute, fontSize = 13.sp,
            )
            OutlinedButton(
                onClick = { ctx.startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Elegir Atlas como asistente", color = Ink) }

            OutlinedButton(onClick = { Rules.openListenerSettings(ctx) }, modifier = Modifier.fillMaxWidth()) {
                Text("Permiso para leer notificaciones", color = Ink)
            }

            Button(
                onClick = {
                    Prefs.token = token; Prefs.mode = mode; Prefs.voice = voice
                    onClose()
                },
                modifier = Modifier.fillMaxWidth().height(52.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Tq, contentColor = Bg),
            ) { Text("Guardar", fontWeight = FontWeight.Bold) }

            OutlinedButton(
                onClick = { ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("Permiso para usar la pantalla", color = Ink) }
        }
    }
}

@Composable
fun Orb(phase: Phase, modifier: Modifier = Modifier) {
    val t = rememberInfiniteTransition(label = "orb")
    val breathe by t.animateFloat(1f, 1.05f, infiniteRepeatable(tween(2000, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "b")
    val spin by t.animateFloat(0f, 360f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "s")
    val ripple by t.animateFloat(0f, 1f, infiniteRepeatable(tween(1600, easing = LinearOutSlowInEasing)), label = "r")
    val accent = if (phase == Phase.LISTENING || phase == Phase.ACTING) Coral else Tq
    Canvas(modifier) {
        val c = Offset(size.width / 2, size.height / 2)
        val r = size.minDimension / 2
        drawCircle(Line_, r * 0.98f, c, style = Stroke(1.dp.toPx()))
        if (phase == Phase.LISTENING || phase == Phase.SPEAKING || phase == Phase.ACTING) {
            drawCircle(accent.copy(alpha = (1 - ripple) * 0.8f), r * (0.62f + 0.36f * ripple), c, style = Stroke(2.dp.toPx()))
        }
        if (phase == Phase.THINKING || phase == Phase.ACTING) {
            drawArc(accent, spin, 70f, false, topLeft = Offset(c.x - r * 0.8f, c.y - r * 0.8f),
                size = androidx.compose.ui.geometry.Size(r * 1.6f, r * 1.6f), style = Stroke(4.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round))
        }
        val core = r * 0.58f * (if (phase == Phase.IDLE) breathe else 1f)
        drawCircle(
            Brush.radialGradient(listOf(Color(0xFFE8FFFB), accent, accent.copy(alpha = 0.35f)), center = Offset(c.x - core * 0.3f, c.y - core * 0.35f), radius = core * 1.4f),
            core, c,
        )
    }
}
