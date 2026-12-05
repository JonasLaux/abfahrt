package dev.wlwidget

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ConfigActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            val colors = when {
                Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(this) else dynamicLightColorScheme(this)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colorScheme = colors) { Screen() }
        }
    }
}

private fun norm(s: String) = s.lowercase().replace("ß", "ss")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Screen() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val stations = remember { ctx.stops().map { it.diva to it.name } }
    var entries by remember { mutableStateOf(ctx.entries()) }
    var query by remember { mutableStateOf("") }
    var picked by remember { mutableStateOf<Pair<String, String>?>(null) }
    var options by remember { mutableStateOf<List<Entry>?>(null) }
    var failed by remember { mutableStateOf(false) }

    fun save(new: List<Entry>) {
        val newStation = new.any { n -> entries.none { it.diva == n.diva } } // only a new station needs data right away
        entries = new
        ctx.prefs().edit().putString("entries", entriesToJson(new)).apply()
        scope.launch { refresh(ctx, force = newStation) }
    }

    fun move(i: Int, by: Int) = save(entries.toMutableList().apply { add(i + by, removeAt(i)) })

    var nearest by remember { mutableStateOf(ctx.prefs().getBoolean("nearest", false)) }
    val nearbyWidget = remember { hasNearbyWidget(ctx) }
    fun granted(p: String) = ctx.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    // Background location only exists from Android 10.
    fun hasLocation() = granted(Manifest.permission.ACCESS_COARSE_LOCATION) &&
        (Build.VERSION.SDK_INT < 29 || granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
    var located by remember { mutableStateOf(hasLocation()) }
    fun locationChanged() {
        located = hasLocation()
        ctx.prefs().edit().remove("hereAt").apply() // fresh fix right away
        scope.launch { refresh(ctx) }
    }
    // Android 11+ opens the location settings page for "Allow all the time" instead of a dialog.
    val askBackground = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { locationChanged() }
    val askLocation = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
        if (r.values.any { it } && !hasLocation()) askBackground.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION) else locationChanged()
    }
    fun allowLocation() = if (granted(Manifest.permission.ACCESS_COARSE_LOCATION)) askBackground.launch(Manifest.permission.ACCESS_BACKGROUND_LOCATION)
        else askLocation.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
    fun setNearest(on: Boolean) {
        nearest = on
        ctx.prefs().edit().putBoolean("nearest", on).apply()
        if (on && !located) allowLocation() else locationChanged()
    }

    LaunchedEffect(picked) {
        val (diva, name) = picked ?: return@LaunchedEffect
        options = null
        failed = false
        runCatching { withContext(Dispatchers.IO) { lineOptions(lines(fetchMonitor(listOf(diva))), diva, name) } }
            .onSuccess { options = it }.onFailure { failed = true }
    }

    Scaffold(topBar = { TopAppBar(title = { Text("Abfahrt") }) }) { pad ->
        LazyColumn(
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = pad.calculateTopPadding() + 8.dp, bottom = pad.calculateBottomPadding() + 16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item { Text("Pinned stops · ${entries.size} of $MAX_ENTRIES", style = MaterialTheme.typography.titleSmall) }
            if (entries.isEmpty()) item { Text("Nothing yet. Add a stop below.", color = MaterialTheme.colorScheme.onSurfaceVariant) }
            itemsIndexed(entries) { i, e ->
                Card {
                    Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Badge(e)
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(e.station, fontWeight = FontWeight.Medium)
                            e.dirs.forEach { Text(it.second, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        }
                        SymbolButton("↑", "Move up", enabled = i > 0) { move(i, -1) }
                        SymbolButton("↓", "Move down", enabled = i < entries.lastIndex) { move(i, 1) }
                        SymbolButton("✕", "Remove") { save(entries.filterIndexed { j, _ -> j != i }) }
                    }
                }
            }
            item {
                ListItem(
                    headlineContent = { Text("Nearest stop first") },
                    supportingContent = { Text("Uses your location to put the closest pinned stop on top.") },
                    trailingContent = { Switch(nearest, null) },
                    modifier = Modifier.padding(top = 8.dp).toggleable(nearest, role = Role.Switch) { setNearest(it) },
                )
                if ((nearest || nearbyWidget) && !located) {
                    Text("Needs location set to “Allow all the time”.", color = MaterialTheme.colorScheme.error)
                    TextButton({ allowLocation() }) { Text("Allow location") }
                }
                Text("For stops near you wherever you are, add the “Stops near you” or “Pinned and near you” widget from your home screen.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (entries.size < MAX_ENTRIES) {
                item {
                    OutlinedTextField(query, { query = it; picked = null }, Modifier.fillMaxWidth().padding(top = 16.dp),
                        label = { Text("Add a stop") }, singleLine = true)
                }
                val selected = picked
                if (selected == null) {
                    if (query.length >= 2) {
                        val q = norm(query)
                        items(stations.filter { norm(it.second).contains(q) }.sortedBy { !norm(it.second).startsWith(q) }.take(8)) { s ->
                            ListItem(headlineContent = { Text(s.second) }, modifier = Modifier.clickable { picked = s })
                        }
                    }
                } else {
                    item { Text("Lines at ${selected.second}", style = MaterialTheme.typography.titleSmall) }
                    val opts = options
                    when {
                        failed -> item { Text("Couldn't load lines. Check your connection.", color = MaterialTheme.colorScheme.error) }
                        opts == null -> item { CircularProgressIndicator(Modifier.padding(8.dp)) }
                        opts.isEmpty() -> item { Text("No departures right now.") }
                        else -> items(opts) { o ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Badge(o)
                                Spacer(Modifier.width(12.dp))
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    val choices = o.dirs.map { "→ ${it.second}" to listOf(it) } +
                                        if (o.dirs.size > 1) listOf("Both directions" to o.dirs) else emptyList()
                                    choices.forEach { (label, dirs) ->
                                        AssistChip(onClick = {
                                            save(entries + o.copy(dirs = dirs))
                                            query = ""
                                            picked = null
                                        }, label = { Text(label) })
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Badge(e: Entry) {
    Box(Modifier.size(44.dp, 26.dp).background(lineColor(e.line, e.type), RoundedCornerShape(8.dp)), contentAlignment = Alignment.Center) {
        Text(e.line, color = Color.White, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelLarge, maxLines = 1)
    }
}

@Composable
private fun SymbolButton(symbol: String, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    IconButton(onClick, Modifier.semantics { contentDescription = label }, enabled = enabled) { Text(symbol, Modifier.clearAndSetSemantics {}) }
}
