@file:OptIn(ExperimentalMaterial3Api::class)

package hr.mojplayer

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.media3.common.Player
import kotlin.math.roundToInt

private val Coral = Color(0xFFFF6A4D)

@Composable
fun PlayerTheme(content: @Composable () -> Unit) {
    val scheme = if (isSystemInDarkTheme()) darkColorScheme(
        primary = Coral, onPrimary = Color(0xFF2A0D06),
        background = Color(0xFF1B1220), onBackground = Color(0xFFF5E9DF),
        surface = Color(0xFF1B1220), onSurface = Color(0xFFF5E9DF),
        surfaceVariant = Color(0xFF2B1E31), onSurfaceVariant = Color(0xFFBBA7B5),
        surfaceContainer = Color(0xFF261A2C),
        secondaryContainer = Color(0xFF4A2F55), onSecondaryContainer = Color(0xFFF5E9DF)
    ) else lightColorScheme(
        primary = Color(0xFFD9472B), onPrimary = Color.White,
        background = Color(0xFFF6EFE8), onBackground = Color(0xFF2A1830),
        surface = Color(0xFFF6EFE8), onSurface = Color(0xFF2A1830),
        surfaceVariant = Color(0xFFEDE1D7), onSurfaceVariant = Color(0xFF76606F),
        surfaceContainer = Color(0xFFFFFAF5),
        secondaryContainer = Color(0xFFF3D3C9), onSecondaryContainer = Color(0xFF2A1830)
    )
    MaterialTheme(colorScheme = scheme, content = content)
}

fun fmt(ms: Long): String {
    val s = ms.coerceAtLeast(0L) / 1000
    return "%d:%02d".format(s / 60, s % 60)
}

@Composable
fun App(vm: MainViewModel) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val snack = remember { SnackbarHostState() }
    val msg = vm.message
    LaunchedEffect(msg) {
        if (msg != null) {
            vm.message = null
            snack.showSnackbar(msg)
        }
    }
    val tabs: List<Pair<String, ImageVector>> = listOf(
        "Traži" to Icons.Filled.Search,
        "Pjesme" to Icons.Filled.LibraryMusic,
        "Playliste" to Icons.Filled.QueueMusic,
        "Zvuk" to Icons.Filled.Equalizer,
        "Instrumenti" to Icons.Filled.Piano
    )
    vm.crashText?.let { txt ->
        val clip = androidx.compose.ui.platform.LocalClipboardManager.current
        AlertDialog(
            onDismissRequest = { vm.crashText = null },
            title = { Text("Aplikacija se prošli put zatvorila") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text("Kopiraj ovaj zapis i pošalji ga da se greška popravi.")
                    Spacer(Modifier.height(8.dp))
                    Text(txt, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    clip.setText(androidx.compose.ui.text.AnnotatedString(txt))
                    vm.crashText = null
                    vm.message = "Zapis greške kopiran"
                }) { Text("Kopiraj") }
            },
            dismissButton = { TextButton(onClick = { vm.crashText = null }) { Text("Zatvori") } }
        )
    }
    Scaffold(
        snackbarHost = { SnackbarHost(snack) },
        topBar = { vm.update?.let { UpdateBanner(vm, it) } },
        bottomBar = {
            Column {
                if (vm.nowId != null) NowPlaying(vm)
                NavigationBar {
                    tabs.forEachIndexed { i, (label, icon) ->
                        NavigationBarItem(
                            selected = tab == i, onClick = { tab = i },
                            icon = { Icon(icon, contentDescription = null) }, label = { Text(label, maxLines = 1, softWrap = false) }
                        )
                    }
                }
            }
        }
    ) { pad ->
        Box(Modifier.padding(pad).fillMaxSize()) {
            when (tab) {
                0 -> SearchScreen(vm)
                1 -> LibraryScreen(vm)
                2 -> PlaylistsScreen(vm)
                3 -> SoundScreen()
                else -> InstrumentsScreen(vm)
            }
        }
    }
}

@Composable
fun UpdateBanner(vm: MainViewModel, r: Updater.Release) {
    Surface(color = MaterialTheme.colorScheme.primary, contentColor = MaterialTheme.colorScheme.onPrimary) {
        Row(
            Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("Nova verzija nikamp (${r.version}) je spremna", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
            val p = vm.updateProgress
            if (p != null) {
                Text("$p%", fontWeight = FontWeight.SemiBold)
            } else {
                FilledTonalButton(onClick = { vm.startUpdate() }) { Text("Ažuriraj") }
            }
        }
    }
}

@Composable
fun ScreenTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, modifier = modifier)
}

@Composable
fun Hint(text: String) {
    Text(text, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
}

// ---------------- svira sada ----------------

@Composable
fun NowPlaying(vm: MainViewModel) {
    var showSleep by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf<Float?>(null) }
    val on = MaterialTheme.colorScheme.primary
    val off = MaterialTheme.colorScheme.onSurfaceVariant
    Surface(color = MaterialTheme.colorScheme.surfaceVariant) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(vm.nowTitle, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(vm.nowArtist, style = MaterialTheme.typography.bodySmall, color = off, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                IconButton(onClick = { showSleep = true }) {
                    Icon(Icons.Filled.Bedtime, "Timer za spavanje", tint = if (vm.sleepLabel != null) on else off)
                }
            }
            val dur = vm.duration.coerceAtLeast(1L)
            Slider(
                value = dragging ?: (vm.position.toFloat() / dur).coerceIn(0f, 1f),
                onValueChange = { dragging = it },
                onValueChangeFinished = { dragging?.let { vm.seekTo((it * dur).toLong()) }; dragging = null }
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(fmt(vm.position), style = MaterialTheme.typography.labelSmall, color = off)
                IconButton(onClick = { vm.toggleShuffle() }) { Icon(Icons.Filled.Shuffle, "Nasumično", tint = if (vm.shuffle) on else off) }
                IconButton(onClick = { vm.prev() }) { Icon(Icons.Filled.SkipPrevious, "Prethodna") }
                FilledIconButton(onClick = { vm.togglePlay() }, modifier = Modifier.size(56.dp)) {
                    Icon(if (vm.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow, if (vm.isPlaying) "Pauza" else "Sviraj")
                }
                IconButton(onClick = { vm.next() }) { Icon(Icons.Filled.SkipNext, "Sljedeća") }
                IconButton(onClick = { vm.cycleRepeat() }) {
                    Icon(
                        if (vm.repeat == Player.REPEAT_MODE_ONE) Icons.Filled.RepeatOne else Icons.Filled.Repeat,
                        "Ponavljanje", tint = if (vm.repeat != Player.REPEAT_MODE_OFF) on else off
                    )
                }
                Text(fmt(vm.duration), style = MaterialTheme.typography.labelSmall, color = off)
            }
            vm.sleepLabel?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = on) }
        }
    }
    if (showSleep) {
        val close = { showSleep = false }
        AlertDialog(
            onDismissRequest = close,
            confirmButton = { TextButton(onClick = close) { Text("Zatvori") } },
            title = { Text("Timer za spavanje") },
            text = {
                Column {
                    listOf(15, 30, 45, 60).forEach { m ->
                        TextButton(onClick = { vm.sleep(m); close() }) { Text("Za $m minuta") }
                    }
                    TextButton(onClick = { vm.sleep(-1); close() }) { Text("Na kraju ove pjesme") }
                    TextButton(onClick = { vm.sleep(0); close() }) { Text("Isključi timer") }
                }
            }
        )
    }
}

// ---------------- traži ----------------

@Composable
fun SearchScreen(vm: MainViewModel) {
    val focus = LocalFocusManager.current
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 12.dp, bottom = 8.dp)) {
            ScreenTitle("Traži glazbu", Modifier.weight(1f))
            IconButton(onClick = { vm.checkUpdate(true) }) { Icon(Icons.Filled.SystemUpdate, "Provjeri ima li nova verzija") }
        }
        OutlinedTextField(
            value = vm.query, onValueChange = { vm.query = it },
            modifier = Modifier.fillMaxWidth(), singleLine = true,
            placeholder = { Text("Pjesma, izvođač ili grupa") },
            leadingIcon = { Icon(Icons.Filled.Search, null) },
            trailingIcon = {
                if (vm.query.isNotEmpty()) IconButton(onClick = { vm.query = "" }) { Icon(Icons.Filled.Close, "Obriši") }
            },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { focus.clearFocus(); vm.search() })
        )
        Spacer(Modifier.height(8.dp))
        val err = vm.searchError
        when {
            vm.searching -> Column(Modifier.fillMaxWidth().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator()
                Spacer(Modifier.height(12.dp))
                Text("Tražim pjesme koje se mogu skinuti: ${vm.searchProgress} %", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            err != null -> Hint(err)
            vm.results.isEmpty() -> Hint("Upiši ime pjesme, izvođača, grupe ili žanr i pritisni traži na tipkovnici. Dodirni rezultat za popis pjesama, pa ih skini. Skinute pjesme su u kartici Pjesme.")
            else -> LazyColumn(Modifier.fillMaxSize()) {
                vm.results.forEach { item ->
                    item(key = "i:" + item.id) { ItemRow(vm, item) }
                    if (vm.openItem == item.id) {
                        val files = vm.itemFiles[item.id]
                        when {
                            vm.itemLoading[item.id] == true -> item(key = "l:" + item.id) {
                                LinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp))
                            }
                            files == null -> {}
                            files.isEmpty() -> item(key = "e:" + item.id) { Hint("Ovdje nema pjesama za skidanje.") }
                            else -> {
                                item(key = "a:" + item.id) {
                                    TextButton(onClick = { vm.downloadAll(item.id) }, modifier = Modifier.padding(start = 8.dp)) {
                                        Icon(Icons.Filled.Download, null)
                                        Spacer(Modifier.width(6.dp))
                                        Text("Skini sve (${files.size})")
                                    }
                                }
                                files.forEach { f -> item(key = "f:" + f.key) { FileRow(vm, f) } }
                            }
                        }
                    }
                }
                item(key = "footer") {
                    Text(
                        "Besplatna i legalna glazba: Internet Archive, ccMixter i Wikimedia Commons (Creative Commons, javno vlasništvo).",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 16.dp)
                    )
                }
            }
        }
    }
}

@Composable
fun ItemRow(vm: MainViewModel, item: IaItem) {
    val open = vm.openItem == item.id
    ListItem(
        modifier = Modifier.clickable { vm.toggleItem(item) },
        headlineContent = { Text(item.title, maxLines = 2, overflow = TextOverflow.Ellipsis, fontWeight = if (open) FontWeight.SemiBold else null) },
        supportingContent = {
            val n = vm.itemFiles[item.id]?.size ?: 0
            val count = if (n == 1) "1 pjesma" else "$n pjesama"
            Text(listOf(item.creator, count).filter { it.isNotBlank() }.joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        leadingContent = { Icon(Icons.Filled.Album, null, tint = MaterialTheme.colorScheme.primary) },
        trailingContent = { Icon(if (open) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown, if (open) "Zatvori" else "Prikaži pjesme") }
    )
}

@Composable
fun FileRow(vm: MainViewModel, f: IaFile) {
    val have = vm.lib.has(f.key)
    val prog = vm.downloading[f.key]
    ListItem(
        modifier = Modifier.padding(start = 24.dp),
        headlineContent = { Text(f.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            Text(listOfNotNull(f.artist, if (f.durationSec > 0) fmt(f.durationSec * 1000L) else null).joinToString(" · "), maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        trailingContent = {
            when {
                have -> IconButton(onClick = { vm.playDownloaded(f.key) }) {
                    Icon(Icons.Filled.PlayCircle, "Skinuto, sviraj", tint = MaterialTheme.colorScheme.primary)
                }
                prog != null -> Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                    if (prog > 0) CircularProgressIndicator(progress = { prog / 100f }, modifier = Modifier.size(28.dp))
                    else CircularProgressIndicator(modifier = Modifier.size(28.dp))
                }
                else -> IconButton(onClick = { vm.download(f) }) { Icon(Icons.Filled.Download, "Skini") }
            }
        }
    )
}

// ---------------- pjesme ----------------

@Composable
fun TrackRow(t: Track, current: Boolean, onClick: () -> Unit, actions: @Composable RowScope.() -> Unit) {
    ListItem(
        modifier = Modifier.clickable(onClick = onClick),
        headlineContent = {
            Text(
                t.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                color = if (current) MaterialTheme.colorScheme.primary else Color.Unspecified,
                fontWeight = if (current) FontWeight.SemiBold else null
            )
        },
        supportingContent = {
            Text(
                listOfNotNull(t.artist, if (t.durationMs > 0) fmt(t.durationMs) else null).joinToString(" · "),
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        },
        trailingContent = { Row(content = actions) }
    )
}

@Composable
fun LibraryScreen(vm: MainViewModel) {
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) vm.importAll(uris)
    }
    var filter by rememberSaveable { mutableStateOf("") }
    var addFor by remember { mutableStateOf<Track?>(null) }
    var delFor by remember { mutableStateOf<Track?>(null) }
    val list = vm.lib.tracks.filter { filter.isBlank() || (it.title + " " + it.artist).contains(filter, ignoreCase = true) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            ScreenTitle("Moje pjesme", Modifier.weight(1f))
            FilledTonalButton(onClick = { pick.launch(arrayOf("audio/*")) }) {
                Icon(Icons.Filled.Add, null)
                Spacer(Modifier.width(6.dp))
                Text("S mobitela")
            }
        }
        if (vm.lib.tracks.size > 5) {
            OutlinedTextField(
                filter, { filter = it }, singleLine = true, placeholder = { Text("Filtriraj") },
                leadingIcon = { Icon(Icons.Filled.FilterList, null) },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
            )
        }
        if (vm.importing) LinearProgressIndicator(Modifier.fillMaxWidth().padding(16.dp))
        if (list.isEmpty()) {
            Hint(if (vm.lib.tracks.isEmpty()) "Još nemaš pjesama. Potraži ih u kartici Traži ili dodaj glazbu koju već imaš na mobitelu." else "Ništa ne odgovara filtru.")
        }
        LazyColumn(Modifier.fillMaxSize()) {
            items(list, key = { it.id }) { t ->
                TrackRow(t, t.id == vm.nowId, onClick = { vm.play(list, list.indexOf(t)) }) {
                    IconButton(onClick = { addFor = t }) { Icon(Icons.Filled.PlaylistAdd, "Dodaj u playlistu") }
                    IconButton(onClick = { delFor = t }) { Icon(Icons.Filled.Delete, "Obriši") }
                }
            }
        }
    }
    addFor?.let { t -> AddToPlaylistDialog(vm, t) { addFor = null } }
    delFor?.let { t ->
        AlertDialog(
            onDismissRequest = { delFor = null },
            title = { Text("Obrisati pjesmu?") },
            text = { Text("„${t.title}” bit će obrisana iz aplikacije i iz svih playlista.") },
            confirmButton = { TextButton(onClick = { vm.deleteTrack(t); delFor = null }) { Text("Obriši") } },
            dismissButton = { TextButton(onClick = { delFor = null }) { Text("Odustani") } }
        )
    }
}

@Composable
fun AddToPlaylistDialog(vm: MainViewModel, t: Track, onDismiss: () -> Unit) {
    var newName by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Dodaj u playlistu") },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Zatvori") } },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                vm.lib.playlists.forEach { p ->
                    TextButton(
                        onClick = { vm.lib.addTo(p.id, t.id); vm.message = "Dodano u „${p.name}”"; onDismiss() },
                        modifier = Modifier.fillMaxWidth()
                    ) { Text(p.name + if (t.id in p.ids) "  ✓" else "", Modifier.fillMaxWidth()) }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(newName, { newName = it }, Modifier.weight(1f), singleLine = true, placeholder = { Text("Nova playlista") })
                    IconButton(onClick = {
                        val n = newName.trim()
                        if (n.isNotEmpty()) {
                            val id = vm.lib.createPlaylist(n)
                            vm.lib.addTo(id, t.id)
                            vm.message = "Dodano u „$n”"
                            onDismiss()
                        }
                    }) { Icon(Icons.Filled.Add, "Napravi i dodaj") }
                }
            }
        }
    )
}

// ---------------- playliste ----------------

@Composable
fun PlaylistsScreen(vm: MainViewModel) {
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    val pl = vm.lib.playlists.find { it.id == open }
    if (pl != null) {
        PlaylistDetail(vm, pl) { open = null }
        return
    }
    var name by rememberSaveable { mutableStateOf("") }
    Column(Modifier.fillMaxSize()) {
        ScreenTitle("Playliste", Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 8.dp))
        Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(name, { name = it }, Modifier.weight(1f), singleLine = true, placeholder = { Text("Naziv nove playliste") })
            Spacer(Modifier.width(8.dp))
            Button(onClick = { if (name.isNotBlank()) { vm.lib.createPlaylist(name.trim()); name = "" } }) { Text("Napravi") }
        }
        if (vm.lib.playlists.isEmpty()) Hint("Nemaš još nijednu playlistu. Upiši naziv gore i dodirni Napravi.")
        LazyColumn(Modifier.fillMaxSize()) {
            items(vm.lib.playlists, key = { it.id }) { p ->
                ListItem(
                    modifier = Modifier.clickable { open = p.id },
                    headlineContent = { Text(p.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    supportingContent = { Text(if (p.ids.size == 1) "1 pjesma" else "${p.ids.size} pjesama") },
                    trailingContent = { IconButton(onClick = { vm.playPlaylist(p) }) { Icon(Icons.Filled.PlayArrow, "Sviraj") } }
                )
            }
        }
    }
}

@Composable
fun PlaylistDetail(vm: MainViewModel, pl: Playlist, onBack: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    val ts = pl.ids.mapNotNull { id -> vm.lib.tracks.find { it.id == id } }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.Filled.ArrowBack, "Natrag") }
            Text(pl.name, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            IconButton(onClick = { confirm = true }) { Icon(Icons.Filled.Delete, "Obriši playlistu") }
        }
        Button(onClick = { vm.playPlaylist(pl) }, enabled = ts.isNotEmpty(), modifier = Modifier.padding(horizontal = 16.dp)) {
            Icon(Icons.Filled.PlayArrow, null)
            Spacer(Modifier.width(6.dp))
            Text("Sviraj sve")
        }
        if (ts.isEmpty()) Hint("Playlista je prazna. U kartici Pjesme dodirni ikonu za dodavanje pokraj pjesme.")
        LazyColumn(Modifier.fillMaxSize()) {
            itemsIndexed(ts, key = { i, t -> "$i-${t.id}" }) { i, t ->
                TrackRow(t, t.id == vm.nowId, onClick = { vm.play(ts, i) }) {
                    IconButton(onClick = { vm.lib.move(pl.id, i, -1) }, enabled = i > 0) { Icon(Icons.Filled.KeyboardArrowUp, "Pomakni gore") }
                    IconButton(onClick = { vm.lib.move(pl.id, i, 1) }, enabled = i < ts.size - 1) { Icon(Icons.Filled.KeyboardArrowDown, "Pomakni dolje") }
                    IconButton(onClick = { vm.lib.removeAt(pl.id, i) }) { Icon(Icons.Filled.Close, "Makni s playliste") }
                }
            }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Obrisati playlistu?") },
            text = { Text("Pjesme ostaju u aplikaciji, briše se samo playlista „${pl.name}”.") },
            confirmButton = { TextButton(onClick = { confirm = false; vm.lib.deletePlaylist(pl.id); onBack() }) { Text("Obriši") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Odustani") } }
        )
    }
}

// ---------------- zvuk / equalizer ----------------

private val presetNames = mapOf(
    "Normal" to "Normalno", "Classical" to "Klasika", "Dance" to "Ples", "Flat" to "Ravno",
    "Folk" to "Folk", "Heavy Metal" to "Heavy metal", "Hip Hop" to "Hip hop", "Jazz" to "Jazz",
    "Pop" to "Pop", "Rock" to "Rock"
)

@Composable
fun SoundScreen() {
    val ctx = LocalContext.current
    var s by remember { mutableStateOf(EqSettings.load(ctx)) }
    val update: (EqSettings) -> Unit = { n ->
        AudioEngine.applySettings(n)
        n.save(ctx)
        s = n
    }
    val eq = AudioEngine.equalizer
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ScreenTitle("Zvuk")
        if (eq == null) {
            Hint("Equalizer će se pojaviti kad pokreneš prvu pjesmu. Ako se ni tada ne pojavi, ovaj mobitel ga ne podržava.")
        } else {
            EqControls(eq, s, update)
        }
        Card {
            Text(
                "Glazba svira i kad ugasiš zaslon ili izađeš iz aplikacije. Upravljaš njome iz obavijesti i sa zaključanog zaslona. " +
                    "Dok je zaslon ugašen, aplikacija ne crta ništa i ne koristi internet, nego radi samo zvuk, pa štedi bateriju.",
                Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium
            )
        }
    }
}

@Composable
fun EqControls(eq: android.media.audiofx.Equalizer, s: EqSettings, update: (EqSettings) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        val n = eq.numberOfBands.toInt()
        val min = eq.bandLevelRange[0].toInt()
        val max = eq.bandLevelRange[1].toInt()
        val levels = (0 until n).map { b ->
            if (s.preset < 0 && b < s.levels.size) s.levels[b]
            else try { eq.getBandLevel(b.toShort()).toInt() } catch (_: Exception) { 0 }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Equalizer", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            Switch(checked = s.enabled, onCheckedChange = { update(s.copy(enabled = it)) })
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                FilterChip(selected = s.preset < 0, onClick = { update(s.copy(preset = -1, levels = levels)) }, label = { Text("Ručno") })
            }
            items((0 until eq.numberOfPresets.toInt()).toList()) { p ->
                val raw = try { eq.getPresetName(p.toShort()) } catch (_: Exception) { "Postavka ${p + 1}" }
                FilterChip(selected = s.preset == p, onClick = { update(s.copy(preset = p)) }, label = { Text(presetNames[raw] ?: raw) })
            }
        }
        for (b in 0 until n) {
            val hz = (try { eq.getCenterFreq(b.toShort()) } catch (_: Exception) { 0 }) / 1000
            val label = when {
                hz >= 1000 && hz % 1000 == 0 -> "${hz / 1000} kHz"
                hz >= 1000 -> "%.1f kHz".format(hz / 1000f)
                else -> "$hz Hz"
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.width(72.dp), style = MaterialTheme.typography.bodySmall)
                Slider(
                    value = levels[b].toFloat().coerceIn(min.toFloat(), max.toFloat()),
                    onValueChange = { v ->
                        val l = levels.toMutableList()
                        l[b] = v.roundToInt()
                        update(s.copy(preset = -1, levels = l))
                    },
                    valueRange = min.toFloat()..max.toFloat(),
                    enabled = s.enabled,
                    modifier = Modifier.weight(1f)
                )
                Text("%+d dB".format(levels[b] / 100), Modifier.width(56.dp), style = MaterialTheme.typography.bodySmall)
            }
        }
        if (AudioEngine.bass != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Bas", Modifier.width(72.dp), style = MaterialTheme.typography.bodySmall)
                Slider(
                    value = s.bass.toFloat(), onValueChange = { update(s.copy(bass = it.roundToInt())) },
                    valueRange = 0f..1000f, enabled = s.enabled, modifier = Modifier.weight(1f)
                )
                Text("${s.bass / 10}%", Modifier.width(56.dp), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

// ---------------- instrumenti ----------------

private data class StemInfo(val idx: Int, val icon: ImageVector, val name: String, val desc: String)

private val stemList = listOf(
    StemInfo(Stems.VOCAL, Icons.Filled.Mic, "Vokal", "Pjevač, 180 Hz – 5 kHz, sredina stereo slike"),
    StemInfo(Stems.GUITAR, Icons.Filled.MusicNote, "Gitara", "Gitare i ostali instrumenti, 80 Hz – 8 kHz"),
    StemInfo(Stems.BASS, Icons.Filled.GraphicEq, "Bas gitara", "35–200 Hz, prati se ton basa i njegovi alikvoti"),
    StemInfo(Stems.KICK, Icons.Filled.Album, "Bas bubanj", "Duboki udarci, 35–120 Hz"),
    StemInfo(Stems.SNARE, Icons.Filled.Adjust, "Doboš", "Mali bubanj, 150–320 Hz i 1,8–6 kHz"),
    StemInfo(Stems.CYMBALS, Icons.Filled.BlurOn, "Činele i hi-hat", "Visoki udarci, iznad 5 kHz")
)

@Composable
fun InstrumentsScreen(vm: MainViewModel) {
    val cur = vm.nowId
    @Suppress("UNUSED_VARIABLE") val refresh = vm.stemsVersion
    val ver = vm.aiVersionOf(cur)
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        ScreenTitle("Instrumenti")
        if (cur == null) {
            Hint("Pusti pjesmu, pa ovdje biraš koji instrumenti sviraju.")
        } else if (ver != 0) {
            AiInstruments(vm, ver)
            if (ver == 6) AiSeparateCard(vm, again = true)
        } else {
            AiSeparateCard(vm)
            QuickInstruments()
        }
    }
}

private data class AiInfo(val idx: Int, val icon: ImageVector, val name: String, val desc: String)

private val aiList = listOf(
    AiInfo(AiStems.LEAD, Icons.Filled.Mic, "Glavni vokal", "Pjevač u sredini"),
    AiInfo(AiStems.BACK, Icons.Filled.RecordVoiceOver, "Prateći vokali", "Back vokali, zborovi, jeka vokala"),
    AiInfo(AiStems.GUITAR, Icons.Filled.MusicNote, "Gitara", "Električna i akustična gitara"),
    AiInfo(AiStems.KEYS, Icons.Filled.Piano, "Klavir i klavijature", "Klavir, synth, orgulje"),
    AiInfo(AiStems.DRUMS, Icons.Filled.Album, "Bubnjevi", "Bas bubanj, doboš, činele"),
    AiInfo(AiStems.BASS, Icons.Filled.GraphicEq, "Bas gitara", "Bas i duboki tonovi"),
    AiInfo(AiStems.OTHER, Icons.Filled.LibraryMusic, "Ostali instrumenti", "Gudači, puhači i ostalo"),
    AiInfo(AiStems.CROWD, Icons.Filled.Groups, "Publika i šum", "Žamor, pljesak, šum dvorane")
)

/** Stari format (.s6) ima samo ove dijelove. */
private val oldList = setOf(AiStems.LEAD, AiStems.GUITAR, AiStems.DRUMS, AiStems.BASS, AiStems.OTHER)

@Composable
fun AiInstruments(vm: MainViewModel, ver: Int) {
    @Suppress("UNUSED_VARIABLE") val refresh = vm.aiVersion
    val on = AiStems.on.toList()
    val rows = if (ver == 8) aiList else aiList.filter { it.idx in oldList }
    fun only(vararg idx: Int) = List(AiStems.COUNT) { it in idx }
    fun without(vararg idx: Int) = List(AiStems.COUNT) { it !in idx }
    val presets: List<Pair<String, List<Boolean>>> = listOf(
        "Sve" to List(AiStems.COUNT) { true },
        "Karaoke (bez vokala)" to without(AiStems.LEAD, AiStems.BACK),
        "Bez glavnog vokala" to without(AiStems.LEAD),
        "Samo vokali" to only(AiStems.LEAD, AiStems.BACK),
        "Samo gitara" to only(AiStems.GUITAR),
        "Bez gitare" to without(AiStems.GUITAR),
        "Samo klavijature" to only(AiStems.KEYS),
        "Samo bubnjevi" to only(AiStems.DRUMS),
        "Bez bubnjeva" to without(AiStems.DRUMS),
        "Samo bas" to only(AiStems.BASS),
        "Bez basa" to without(AiStems.BASS),
        "Bez publike" to without(AiStems.CROWD)
    ).filter { ver == 8 || !(it.first.contains("klavijature") || it.first.contains("publike") || it.first.contains("glavnog")) }
    Text(
        "Ova pjesma je razdvojena AI-jem. Pali i gasi instrumente, a klizačem podesi glasnoću svakog (0–150 %).",
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
    Card {
        Column(Modifier.padding(vertical = 4.dp)) {
            rows.forEachIndexed { n, st ->
                if (n > 0) HorizontalDivider()
                StemRow(st.icon, st.name, st.desc, on[st.idx]) { v ->
                    vm.setAi(on.toMutableList().also { it[st.idx] = v })
                }
                if (on[st.idx]) {
                    var lv by remember(st.idx, vm.aiVersion) { mutableFloatStateOf(AiStems.level[st.idx]) }
                    Row(Modifier.padding(start = 72.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Slider(
                            value = lv, onValueChange = { lv = it; AiStems.level[st.idx] = it },
                            onValueChangeFinished = { vm.setLevel(st.idx, lv) },
                            valueRange = 0f..1.5f, modifier = Modifier.weight(1f)
                        )
                        Text("${(lv * 100).roundToInt()} %", Modifier.width(52.dp), style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
    }
    Text("Brzi odabir", fontWeight = FontWeight.SemiBold)
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(presets) { (name, st) ->
            FilterChip(selected = on == st, onClick = { vm.setAi(st) }, label = { Text(name) })
        }
    }
    TextButton(onClick = { for (i in 0 until AiStems.COUNT) vm.setLevel(i, 1f) }) { Text("Vrati sve glasnoće na 100 %") }
}

@Composable
fun AiSeparateCard(vm: MainViewModel, again: Boolean = false) {
    val busy = vm.aiBusyId
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (again) "Razdvoji ponovno, s više instrumenata" else "AI razdvajanje", fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleMedium)
            Text(
                if (again) "Ova pjesma je razdvojena starijom verzijom. Ponovnim razdvajanjem dobivaš i prateće vokale, klavijature te publiku i šum."
                else "Čisto odvaja glavni i prateće vokale, gitaru, klavijature, bubnjeve, bas, ostale instrumente te publiku i šum. " +
                    "Pjesma se razdvaja samo jednom; poslije se instrumenti pale i gase trenutno. Prvi put se skida AI model od 69 MB. " +
                    "Razdvajanje radi u pozadini: možeš spustiti aplikaciju, a napredak vidiš u obavijesti.",
                style = MaterialTheme.typography.bodyMedium
            )
            if (busy != null) {
                val eta = vm.aiEta
                val etaTxt = when {
                    eta < 0 -> ""
                    eta < 60 -> " · još oko $eta s"
                    else -> " · još oko ${(eta + 30) / 60} min"
                }
                val loadingModel = vm.aiStatus.startsWith("Učitavam")
                Text(
                    if (loadingModel) vm.aiStatus + "…" else "${vm.aiStatus}: ${vm.aiProgress} %$etaTxt",
                    fontWeight = FontWeight.SemiBold
                )
                if (loadingModel) LinearProgressIndicator(Modifier.fillMaxWidth())
                else LinearProgressIndicator(progress = { vm.aiProgress / 100f }, modifier = Modifier.fillMaxWidth())
                TextButton(onClick = { vm.cancelSeparation() }) { Text("Prekini") }
            } else {
                val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { vm.separateCurrent() }
                Button(onClick = {
                    if (android.os.Build.VERSION.SDK_INT >= 33) notifPerm.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                    else vm.separateCurrent()
                }) {
                    Icon(Icons.Filled.AutoAwesome, null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (again) "Razdvoji ponovno" else "Razdvoji ovu pjesmu")
                }
            }
        }
    }
}

@Composable
fun QuickInstruments() {
    val ctx = LocalContext.current
    val on = remember { mutableStateListOf(*Stems.on.toTypedArray()) }
    fun apply(values: List<Boolean>) {
        values.forEachIndexed { i, v -> Stems.on[i] = v; on[i] = v }
        Stems.save(ctx)
    }
    fun only(vararg idx: Int) = List(Stems.COUNT) { it in idx }
    fun without(vararg idx: Int) = List(Stems.COUNT) { it !in idx }
    val presets: List<Pair<String, List<Boolean>>> = listOf(
        "Sve" to List(Stems.COUNT) { true },
        "Bez vokala" to without(Stems.VOCAL),
        "Samo vokal" to only(Stems.VOCAL),
        "Samo bubnjevi" to only(Stems.KICK, Stems.SNARE, Stems.CYMBALS),
        "Bez bas gitare" to without(Stems.BASS)
    )
    Text("Brzo razdvajanje (bez AI-ja, približno)", fontWeight = FontWeight.SemiBold)
    Card {
        Column(Modifier.padding(vertical = 4.dp)) {
            stemList.forEachIndexed { n, st ->
                if (n > 0) HorizontalDivider()
                StemRow(st.icon, st.name, st.desc, on[st.idx]) { v ->
                    apply(on.toList().toMutableList().also { it[st.idx] = v })
                }
            }
        }
    }
    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        items(presets) { (name, st) ->
            FilterChip(selected = on.toList() == st, onClick = { apply(st) }, label = { Text(name) })
        }
    }
}

@Composable
fun StemRow(icon: ImageVector, name: String, desc: String, on: Boolean, onChange: (Boolean) -> Unit) {
    ListItem(
        modifier = Modifier.clickable { onChange(!on) },
        leadingContent = { Icon(icon, null, tint = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant) },
        headlineContent = { Text(name, fontWeight = FontWeight.SemiBold) },
        supportingContent = { Text(desc) },
        trailingContent = { Switch(checked = on, onCheckedChange = onChange) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent)
    )
}
