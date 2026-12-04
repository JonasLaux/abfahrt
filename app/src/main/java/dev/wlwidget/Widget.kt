package dev.wlwidget

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.PowerManager
import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.ColorFilter
import androidx.glance.GlanceTheme
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalSize
import androidx.glance.action.ActionParameters
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.ActionCallback
import androidx.glance.appwidget.action.actionRunCallback
import androidx.glance.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.glance.background
import androidx.glance.currentState
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.height
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.DateFormat
import java.util.Date
import kotlin.coroutines.resume

private val NOW = longPreferencesKey("now")
private const val TICK = "dev.wlwidget.TICK"

/** Fetches live data (at most every 15 s, the API's fair-use limit) and redraws every widget. */
suspend fun refresh(ctx: Context, force: Boolean = false) = withContext(Dispatchers.IO) {
    val p = ctx.prefs()
    val entries = ctx.entries()
    val now = System.currentTimeMillis()
    if (entries.isNotEmpty() && (force || now - p.getLong("fetchedAt", 0) >= 15_000)) {
        // On failure the old data stays and the footer's time shows how stale it is.
        runCatching { fetchMonitor(entries.map { it.diva }.toSet()) }
            .onSuccess { p.edit().putString("snapshot", it).putLong("fetchedAt", now).apply() }
    }
    // At most one location attempt every 2 minutes, failed ones included, keeps battery use and redraw delays low.
    if (p.getBoolean("nearest", false) && now - p.getLong("hereAt", 0) >= 120_000) {
        p.edit().putLong("hereAt", now).apply()
        currentLocation(ctx)?.let { p.edit().putFloat("lat", it.latitude.toFloat()).putFloat("lon", it.longitude.toFloat()).apply() }
    }
    for (id in GlanceAppWidgetManager(ctx).getGlanceIds(DeparturesWidget::class.java)) {
        updateAppWidgetState(ctx, id) { it[NOW] = now } // state change forces a redraw with fresh countdowns
        DeparturesWidget().update(ctx, id)
    }
}

class DeparturesWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) = provideContent {
        GlanceTheme { Content(context, currentState(NOW) ?: System.currentTimeMillis()) }
    }
}

class RefreshAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) = refresh(context)
}

class WidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = DeparturesWidget()

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        super.onUpdate(context, appWidgetManager, appWidgetIds)
        // Non-wakeup alarm: Android holds it while the screen is off and fires it as soon as the
        // screen comes on, so this gives "every minute while on, plus right after unlock" at no battery cost.
        alarms(context).setRepeating(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime(), 60_000, tick(context))
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        alarms(context).cancel(tick(context))
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TICK) return super.onReceive(context, intent)
        // The alarm can still fire with the screen off if something else keeps the phone awake.
        if (!context.getSystemService(PowerManager::class.java).isInteractive) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try { refresh(context) } finally { pending.finish() }
        }
    }

    private fun alarms(ctx: Context) = ctx.getSystemService(AlarmManager::class.java)
    private fun tick(ctx: Context) = PendingIntent.getBroadcast(
        ctx, 0, Intent(ctx, WidgetReceiver::class.java).setAction(TICK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}

@Composable
private fun Content(ctx: Context, now: Long) {
    val p = ctx.prefs()
    val entries = ctx.entries()
    val snapshot = p.getString("snapshot", null)
    val fetchedAt = p.getLong("fetchedAt", 0)
    val muted = TextStyle(color = GlanceTheme.colors.onSurfaceVariant, fontSize = 11.sp)

    Column(
        GlanceModifier.fillMaxSize().background(GlanceTheme.colors.widgetBackground).cornerRadius(24.dp)
            .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 10.dp)
            .clickable(if (entries.isEmpty()) actionStartActivity<ConfigActivity>() else actionRunCallback<RefreshAction>()),
    ) {
        if (entries.isEmpty()) {
            Text("Tap to add stops", style = TextStyle(color = GlanceTheme.colors.onSurface, fontSize = 15.sp))
        } else {
            val all = lines(snapshot ?: "{}") // parse once per redraw
            val near = if (!p.getBoolean("nearest", false) || !p.contains("lat")) null
                else nearestStation(entries, stopPositions(snapshot ?: "{}"), p.getFloat("lat", 0f).toDouble(), p.getFloat("lon", 0f).toDouble())
            // Laid out like a platform display: each station once, then one row per line and direction.
            // Only whole rows that fit are shown, so small sizes drop rows instead of clipping them.
            var room = LocalSize.current.height - 22.dp - 16.dp
            val groups = entries.sortedBy { it.diva != near }.groupBy { it.diva }.values // keeps first-seen order
            for ((i, group) in groups.withIndex()) {
                val isNear = group[0].diva == near
                var budget = room - 26.dp - (if (isNear) 12.dp else if (i > 0) 6.dp else 0.dp)
                val shown = mutableListOf<Entry>()
                for (e in group) {
                    if (32.dp * e.dirs.size > budget) break
                    budget -= 32.dp * e.dirs.size
                    shown += e
                }
                if (shown.isEmpty()) break
                room = budget
                Station(shown, all, now, isNear, dim = near != null && !isNear, first = i == 0)
                if (shown.size < group.size) break
            }
        }
        Spacer(GlanceModifier.defaultWeight())
        val updated = if (fetchedAt == 0L) "Loading…" else "Minutes · updated " + DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(fetchedAt))
        Text(if (fetchedAt > 0 && now - fetchedAt > 180_000) "$updated · offline" else updated, style = muted)
    }
}

/** One station: a bold header with a pin, then its rows. The nearest station sits in a highlighted card. */
@Composable
private fun Station(group: List<Entry>, all: List<Pair<String, JSONObject>>, now: Long, isNear: Boolean, dim: Boolean, first: Boolean) {
    val c = GlanceTheme.colors
    val headColor = if (dim) c.onSurfaceVariant else c.onSurface
    // The nearest station is always first, so its card needs no top gap.
    val box = if (isNear) GlanceModifier.fillMaxWidth().background(c.secondaryContainer).cornerRadius(16.dp)
        .padding(start = 10.dp, end = 8.dp, top = 8.dp, bottom = 4.dp)
    else GlanceModifier.fillMaxWidth().padding(top = if (first) 0.dp else 6.dp)
    Column(box) {
        Row(GlanceModifier.fillMaxWidth().height(22.dp), verticalAlignment = Alignment.CenterVertically) {
            Image(ImageProvider(R.drawable.ic_pin), null, GlanceModifier.size(16.dp), colorFilter = ColorFilter.tint(headColor))
            Spacer(GlanceModifier.width(6.dp))
            Text(group[0].station, GlanceModifier.defaultWeight(), TextStyle(color = headColor, fontWeight = FontWeight.Bold, fontSize = 15.sp), maxLines = 1)
            if (isNear) {
                Row(GlanceModifier.background(c.primary).cornerRadius(8.dp).padding(start = 6.dp, end = 8.dp, top = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Image(ImageProvider(R.drawable.ic_near), null, GlanceModifier.size(12.dp), colorFilter = ColorFilter.tint(c.onPrimary))
                    Spacer(GlanceModifier.width(4.dp))
                    Text("Nearest", style = TextStyle(color = c.onPrimary, fontWeight = FontWeight.Medium, fontSize = 11.sp))
                }
            }
        }
        Spacer(GlanceModifier.height(4.dp))
        group.forEach { e -> departures(all, e).forEach { DepartureRow(e, it, now) } }
    }
}

/**
 * Where the phone is, or null without permission. Asks for a fresh fix (Android 11+) and falls back to the last known one.
 * Needs "Allow all the time", as the widget refreshes in the background.
 */
@SuppressLint("MissingPermission")
private suspend fun currentLocation(ctx: Context): Location? {
    if (ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) return null
    val lm = ctx.getSystemService(LocationManager::class.java)
    val fresh = if (Build.VERSION.SDK_INT < 30) null else withTimeoutOrNull(5_000) {
        val provider = if (Build.VERSION.SDK_INT >= 31 && lm.hasProvider(LocationManager.FUSED_PROVIDER)) LocationManager.FUSED_PROVIDER
            else LocationManager.NETWORK_PROVIDER.takeIf { lm.isProviderEnabled(it) } ?: LocationManager.GPS_PROVIDER
        suspendCancellableCoroutine<Location?> { cont ->
            val cancel = CancellationSignal()
            cont.invokeOnCancellation { cancel.cancel() }
            runCatching { lm.getCurrentLocation(provider, cancel, Runnable::run) { cont.resume(it) } }.onFailure { cont.resume(null) }
        }
    }
    return fresh ?: lm.getProviders(true).mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
}

@Composable
private fun DepartureRow(e: Entry, d: DirTimes, now: Long) {
    val up = upcoming(d, now)
    // Live times are in the accent colour, timetable-only times are muted.
    val live = GlanceTheme.colors.primary
    val muted = GlanceTheme.colors.onSurfaceVariant
    fun tint(dep: Departure) = if (dep.realtime) live else muted
    Row(GlanceModifier.fillMaxWidth().height(32.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            GlanceModifier.size(40.dp, 24.dp).background(lineColor(e.line, e.type)).cornerRadius(6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(e.line, style = TextStyle(color = ColorProvider(Color.White), fontWeight = FontWeight.Bold, fontSize = 13.sp), maxLines = 1)
        }
        Spacer(GlanceModifier.width(12.dp))
        Text("to ", style = TextStyle(color = muted, fontSize = 15.sp))
        Text(d.towards, GlanceModifier.defaultWeight(), TextStyle(color = GlanceTheme.colors.onSurface, fontSize = 15.sp), maxLines = 1)
        // Fixed-width columns keep the minutes aligned down the widget: the next departure large, the two after it small.
        Box(GlanceModifier.width(44.dp), contentAlignment = Alignment.CenterEnd) {
            val dep = up.firstOrNull()
            val m = dep?.let { minutes(it.at, now) }
            Text(if (m == null) "–" else if (m == 0) "now" else "$m", style = TextStyle(
                color = if (dep == null) muted else tint(dep), fontWeight = FontWeight.Bold, fontSize = 20.sp))
        }
        Row(GlanceModifier.width(56.dp), horizontalAlignment = Alignment.End) {
            up.drop(1).forEach { dep ->
                Text("  ${minutes(dep.at, now)}", style = TextStyle(color = tint(dep), fontWeight = FontWeight.Medium, fontSize = 14.sp))
            }
        }
    }
}
