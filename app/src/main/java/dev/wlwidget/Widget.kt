package dev.wlwidget

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.ComponentName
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.edit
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date
import kotlin.coroutines.resume

private val REDRAW = longPreferencesKey("redraw")
private const val TICK = "dev.wlwidget.TICK"
private const val ROLLOVER = "dev.wlwidget.ROLLOVER"
private const val TAP_INTERVAL_MS = 10_000L
private const val REQUEST_INTERVAL_MS = 15_000L
private const val OFFLINE_AFTER_MS = 180_000L
private val NARROW_WIDTH = 280.dp
private val COMPACT_ROW_HEIGHT = 28.dp
private val refreshLock = Mutex()

/** The widget kinds in the picker. Each has its own receiver, so one home screen can mix them. */
enum class Mode { PINNED, NEARBY, BOTH }

private val RECEIVERS = listOf(WidgetReceiver::class.java, NearbyReceiver::class.java, BothReceiver::class.java)

private fun widgetCount(ctx: Context, receivers: List<Class<*>>) =
    AppWidgetManager.getInstance(ctx).let { am -> receivers.sumOf { am.getAppWidgetIds(ComponentName(ctx, it)).size } }

fun hasNearbyWidget(ctx: Context) = widgetCount(ctx, RECEIVERS.drop(1)) > 0

private fun modeOf(ctx: Context, appWidgetId: Int) =
    when (AppWidgetManager.getInstance(ctx).getAppWidgetInfo(appWidgetId)?.provider?.className) {
        NearbyReceiver::class.java.name -> Mode.NEARBY
        BothReceiver::class.java.name -> Mode.BOTH
        else -> Mode.PINNED
    }

/** Automatic updates and taps share one request and one snapshot across all widget kinds. */
suspend fun refresh(ctx: Context, force: Boolean = false) = withContext(Dispatchers.IO) {
    refreshLock.withLock { updateSnapshot(ctx, force) }
    redraw(ctx)
}

private suspend fun redraw(ctx: Context, widgetId: Int? = null) {
    val manager = GlanceAppWidgetManager(ctx)
    for (id in manager.getGlanceIds(DeparturesWidget::class.java)) {
        if (widgetId != null && manager.getAppWidgetId(id) != widgetId) continue
        updateAppWidgetState(ctx, id) { it[REDRAW] = System.currentTimeMillis() }
        DeparturesWidget().update(ctx, id)
    }
}

private suspend fun updateSnapshot(ctx: Context, force: Boolean) {
    val p = ctx.prefs()
    val now = System.currentTimeMillis()
    val wantsNearby = hasNearbyWidget(ctx)
    // At most one location attempt every 2 minutes, failed ones included, keeps battery use and redraw delays low.
    if ((wantsNearby || p.getBoolean("nearest", false)) && now - p.getLong("hereAt", 0) >= 120_000) {
        p.edit { putLong("hereAt", now) }
        currentLocation(ctx)?.let { p.edit { putFloat("lat", it.latitude.toFloat()).putFloat("lon", it.longitude.toFloat()) } }
    }
    val nearby = if (!wantsNearby || !p.contains("lat")) ""
        else nearbyStops(ctx.stops(), p.getFloat("lat", 0f).toDouble(), p.getFloat("lon", 0f).toDouble()).joinToString(",") { it.diva }
    val divas = ctx.entries().map { it.diva }.toSet() + nearby.split(',').filter { it.isNotEmpty() }
    if (divas.isEmpty()) return
    val elapsed = SystemClock.elapsedRealtime()
    val moved = nearby != p.getString("requestedNearby", p.getString("nearby", ""))
    if (!force && !moved && remainingMs(p.getLong("lastRequest", -1), elapsed, REQUEST_INTERVAL_MS) > 0) return
    // Count failed attempts too, but only replace the snapshot and its timestamp on success.
    p.edit { putLong("lastRequest", elapsed).putString("requestedNearby", nearby) }
    runCatching { fetchMonitor(divas) }
        .onSuccess {
            p.edit {
                putString("snapshot", it).putLong("fetchedAt", System.currentTimeMillis()).putString("nearby", nearby)
                remove("refreshFailed")
            }
        }
        .onFailure { p.edit { putBoolean("refreshFailed", true) } }
}

class DeparturesWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val widgetId = GlanceAppWidgetManager(context).getAppWidgetId(id)
        val mode = modeOf(context, widgetId)
        provideContent {
            GlanceTheme {
                currentState(REDRAW) // Invalidate on new data. Always render against the actual clock.
                Content(context, widgetId, mode, System.currentTimeMillis())
            }
        }
    }
}

class RefreshAction : ActionCallback {
    override suspend fun onAction(context: Context, glanceId: GlanceId, parameters: ActionParameters) {
        // Reserve the tap before any location or network work. Rejected taps never restart the cooldown.
        synchronized(RefreshAction::class.java) {
            val p = context.prefs()
            val now = SystemClock.elapsedRealtime()
            if (remainingMs(p.getLong("lastTap", -1), now, TAP_INTERVAL_MS) > 0) return
            p.edit { putLong("lastTap", now) }
        }
        redraw(context) // Show the cooldown even if fetching takes a while.
        refresh(context)
    }
}

private fun rollover(ctx: Context, widgetId: Int) = PendingIntent.getBroadcast(
    ctx, widgetId, Intent(ctx, WidgetReceiver::class.java).setAction(ROLLOVER)
        .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId), PendingIntent.FLAG_IMMUTABLE,
)

/** Pinned stops only. Keeps its original name so widgets placed before the other kinds existed stay put. */
open class WidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = DeparturesWidget()

    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        super.onUpdate(context, appWidgetManager, appWidgetIds)
        // Non-wakeup alarm: Android holds it while the screen is off and fires it as soon as the
        // screen comes on, so this gives "every minute while on, plus right after unlock" at no battery cost.
        alarms(context).setRepeating(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime(), 60_000, tick(context))
        context.sendBroadcast(Intent(context, WidgetReceiver::class.java).setAction(TICK)) // the alarm is inexact; a new nearby widget needs stops now
    }

    override fun onDisabled(context: Context) {
        super.onDisabled(context)
        if (widgetCount(context, RECEIVERS) == 0) alarms(context).cancel(tick(context)) // the alarm is shared by all kinds
    }

    override fun onDeleted(context: Context, appWidgetIds: IntArray) {
        super.onDeleted(context, appWidgetIds)
        appWidgetIds.forEach { alarms(context).cancel(rollover(context, it)) }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TICK && intent.action != ROLLOVER) return super.onReceive(context, intent)
        // A pending rollover can retire a countdown while the screen is off, without fetching or rearming.
        if (intent.action == TICK && !context.getSystemService(PowerManager::class.java).isInteractive) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (intent.action == TICK) refresh(context)
                else redraw(context, intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1))
            } finally { pending.finish() }
        }
    }

    private fun alarms(ctx: Context) = ctx.getSystemService(AlarmManager::class.java)
    private fun tick(ctx: Context) = PendingIntent.getBroadcast(
        ctx, 0, Intent(ctx, WidgetReceiver::class.java).setAction(TICK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
}

class NearbyReceiver : WidgetReceiver()
class BothReceiver : WidgetReceiver()

@Composable
private fun Content(ctx: Context, widgetId: Int, mode: Mode, renderedAt: Long) {
    val p = ctx.prefs()
    val entries = if (mode == Mode.NEARBY) emptyList() else ctx.entries()
    val snapshot = p.getString("snapshot", null)
    val fetchedAt = p.getLong("fetchedAt", 0)
    val located = p.contains("lat")
    val lat = p.getFloat("lat", 0f).toDouble()
    val lon = p.getFloat("lon", 0f).toDouble()
    val all = lines(snapshot ?: "{}") // parse once per redraw

    // Without permission the last position would freeze the widget in a place you left long ago.
    val hasLocation = ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    val near = if (mode == Mode.NEARBY || !p.getBoolean("nearest", false) || !located || !hasLocation) null
        else nearestStation(entries, ctx.stops(), lat, lon)
    // Each station once, as (rows, from location). Pinned come first so they are always visible.
    val pinned = entries.sortedBy { it.diva != near }.groupBy { it.diva }.values.map { it to false } // keeps first-seen order
    val names = if (mode == Mode.PINNED) emptyMap() else ctx.stops().associate { it.diva to it.name }
    val nearby = if (mode == Mode.PINNED || !hasLocation) emptyList() else p.getString("nearby", "")!!.split(',')
        .filter { d -> d.isNotEmpty() && entries.none { it.diva == d } }
        .map { d -> lineOptions(all, d, names[d] ?: d).sortedBy { rank(it.type) } to true }.filter { it.first.isNotEmpty() }
    val empty = when {
        pinned.isNotEmpty() || nearby.isNotEmpty() -> null
        mode == Mode.PINNED -> "Tap to add stops"
        !hasLocation -> "Tap to allow location"
        !located -> "Finding stops near you…"
        snapshot == null -> "Loading…"
        else -> "No departures within $NEARBY_METERS m"
    }

    val setup = empty?.startsWith("Tap") == true
    val refresh = actionRunCallback<RefreshAction>()
    val tappedAt = p.getLong("lastTap", -1)
    val groups = pinned + nearby
    val times = groups.flatMap { it.first }.associateWith { departures(all, it) }
    val size = LocalSize.current
    // Keep the normal layout wherever the first line fits, including both directions.
    val roomForStations = size.height - 14.dp - 24.dp // padding and refresh footer
    val firstDirections = groups.firstOrNull()?.first?.first()?.dirs?.size ?: 1
    val short = roomForStations < stationHeader(near != null, first = true) + 32.dp * firstDirections
    val inset = if (size.width < NARROW_WIDTH) 10.dp else 16.dp
    Column(
        GlanceModifier.fillMaxSize().background(GlanceTheme.colors.widgetBackground).cornerRadius(24.dp)
            .padding(start = inset, end = inset, top = if (short) 6.dp else 10.dp, bottom = if (short) 6.dp else 4.dp)
            .clickable(if (setup) actionStartActivity<ConfigActivity>() else refresh),
        verticalAlignment = if (short) Alignment.CenterVertically else Alignment.Top,
    ) {
        var now by remember(renderedAt) { mutableLongStateOf(renderedAt) }
        val cooldown = remainingMs(tappedAt, SystemClock.elapsedRealtime(), TAP_INTERVAL_MS)
        val next = times.values.flatten().mapNotNull { nextChange(upcoming(it, now), now) }.minOrNull()
        val readyAt = if (cooldown > 0) System.currentTimeMillis() + cooldown else null
        val deadline = listOfNotNull(next, readyAt).minOrNull()
        // One clock for all rows. Keep a non-waking fallback if Glance ends the composition.
        LaunchedEffect(deadline, now) {
            val alarms = ctx.getSystemService(AlarmManager::class.java)
            val intent = rollover(ctx, widgetId)
            if (deadline != null && ctx.getSystemService(PowerManager::class.java).isInteractive) {
                alarms.set(AlarmManager.RTC, deadline, intent)
                delay(deadline - System.currentTimeMillis())
                now = System.currentTimeMillis()
            } else alarms.cancel(intent)
        }
        if (empty != null) {
            Text(empty, style = TextStyle(color = GlanceTheme.colors.onSurface, fontSize = 15.sp))
        } else if (short) {
            val (group, fromLocation) = groups.first()
            val offline = if (fetchedAt == 0L) p.getBoolean("refreshFailed", false) else now - fetchedAt > OFFLINE_AFTER_MS
            CompactHeader(group.first().station, fromLocation || near != null, offline, cooldown > 0)
            val slots = ((size.height - 12.dp - 20.dp) / COMPACT_ROW_HEIGHT).toInt().coerceAtLeast(1)
            compactRows(group, times, slots, now).forEach { (e, d) -> DepartureRow(e, d, now, short = true) }
        } else {
            // Laid out like a platform display: each station once, then one row per line and direction.
            // Only whole rows that fit are shown, so small sizes drop rows instead of clipping them.
            var room = roomForStations
            for ((i, g) in groups.withIndex()) {
                val (group, fromLocation) = g
                val isNear = group[0].diva == near
                var budget = room - stationHeader(isNear, first = i == 0)
                val shown = mutableListOf<Entry>()
                for (e in group) {
                    if (32.dp * e.dirs.size > budget) break
                    budget -= 32.dp * e.dirs.size
                    shown += e
                }
                if (shown.isEmpty()) break
                room = budget
                Station(shown, times, now, isNear, dim = near != null && !isNear && !fromLocation, first = i == 0, fromLocation)
                if (shown.size < group.size) break
            }
        }
        if (!short && !setup) {
            Spacer(GlanceModifier.defaultWeight())
            RefreshFooter(cooldown > 0, fetchedAt, now, p.getBoolean("refreshFailed", false))
        }
    }
}

private fun stationHeader(isNear: Boolean, first: Boolean) = 26.dp + (if (isNear) 12.dp else if (first) 0.dp else 6.dp)

@Composable
private fun CompactHeader(station: String, useLocation: Boolean, offline: Boolean, coolingDown: Boolean) {
    val c = GlanceTheme.colors
    Row(GlanceModifier.fillMaxWidth().height(20.dp), verticalAlignment = Alignment.CenterVertically) {
        Image(ImageProvider(if (useLocation) R.drawable.ic_near else R.drawable.ic_pin), null,
            GlanceModifier.size(14.dp), colorFilter = ColorFilter.tint(c.onSurface))
        Spacer(GlanceModifier.width(4.dp))
        Text(station, GlanceModifier.defaultWeight(),
            TextStyle(color = c.onSurface, fontWeight = FontWeight.Bold, fontSize = 14.sp), maxLines = 1)
        Text(if (offline) "offline" else "min", style = TextStyle(color = c.onSurfaceVariant, fontSize = 11.sp))
        Spacer(GlanceModifier.width(4.dp))
        Image(ImageProvider(R.drawable.ic_refresh), "Refresh departures", GlanceModifier.size(16.dp),
            colorFilter = ColorFilter.tint(if (coolingDown) c.onSurfaceVariant else c.primary))
    }
}

/** Keep line order. If only one direction fits, prefer the next train still due. */
internal fun compactRows(group: List<Entry>, times: Map<Entry, List<DirTimes>>, slots: Int, now: Long) = buildList {
    for (entry in group) {
        val remaining = slots - size
        if (remaining <= 0) break
        val directions = times.getValue(entry)
        val visible = if (directions.size <= remaining) directions else
            directions.sortedBy { upcoming(it, now).firstOrNull()?.at ?: Long.MAX_VALUE }.take(remaining)
        visible.forEach { add(entry to it) }
    }
}

@Composable
private fun RefreshFooter(coolingDown: Boolean, fetchedAt: Long, now: Long, failed: Boolean) {
    val muted = GlanceTheme.colors.onSurfaceVariant
    val status = when {
        coolingDown && failed -> "Couldn't refresh · Try again soon"
        coolingDown && now - fetchedAt in 0 until (REQUEST_INTERVAL_MS + TAP_INTERVAL_MS) -> "Up to date · Please wait"
        coolingDown -> "Refreshing…"
        fetchedAt == 0L -> if (failed) "Couldn't refresh" else "Refresh"
        else -> "Minutes · updated " + DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(fetchedAt)) +
            if (now - fetchedAt > OFFLINE_AFTER_MS) " · offline" else ""
    }
    Row(GlanceModifier.fillMaxWidth().height(24.dp).clickable(actionRunCallback<RefreshAction>()), verticalAlignment = Alignment.CenterVertically) {
        Image(ImageProvider(R.drawable.ic_refresh), "Refresh departures", GlanceModifier.size(20.dp),
            colorFilter = ColorFilter.tint(if (coolingDown) muted else GlanceTheme.colors.primary))
        Spacer(GlanceModifier.width(6.dp))
        Text(status, style = TextStyle(color = muted, fontSize = 11.sp), maxLines = 1)
    }
}

/** Subway, then train, then tram, then the rest, so a small widget keeps the fastest lines at a busy stop. */
private fun rank(type: String) = listOf("ptMetro", "ptTrainS", "ptTram").indexOfFirst { type.startsWith(it) }.let { if (it < 0) 3 else it }

/**
 * One station: a bold header with a pin, or an arrow for stops found by location, then its rows.
 * The nearest pinned station sits in a highlighted card.
 */
@Composable
private fun Station(group: List<Entry>, times: Map<Entry, List<DirTimes>>, now: Long, isNear: Boolean, dim: Boolean, first: Boolean, fromLocation: Boolean) {
    val c = GlanceTheme.colors
    val headColor = if (dim) c.onSurfaceVariant else c.onSurface
    // The nearest station is always first, so its card needs no top gap.
    val box = if (isNear) GlanceModifier.fillMaxWidth().background(c.secondaryContainer).cornerRadius(16.dp)
        .padding(start = 10.dp, end = 8.dp, top = 8.dp, bottom = 4.dp)
    else GlanceModifier.fillMaxWidth().padding(top = if (first) 0.dp else 6.dp)
    Column(box) {
        Row(GlanceModifier.fillMaxWidth().height(22.dp), verticalAlignment = Alignment.CenterVertically) {
            Image(ImageProvider(if (fromLocation) R.drawable.ic_near else R.drawable.ic_pin), null, GlanceModifier.size(16.dp), colorFilter = ColorFilter.tint(headColor))
            Spacer(GlanceModifier.width(6.dp))
            Text(group[0].station, GlanceModifier.defaultWeight(), TextStyle(color = headColor, fontWeight = FontWeight.Bold, fontSize = 15.sp), maxLines = 1)
            if (isNear && LocalSize.current.width >= 250.dp) {
                Row(GlanceModifier.background(c.primary).cornerRadius(8.dp).padding(start = 6.dp, end = 8.dp, top = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Image(ImageProvider(R.drawable.ic_near), null, GlanceModifier.size(12.dp), colorFilter = ColorFilter.tint(c.onPrimary))
                    Spacer(GlanceModifier.width(4.dp))
                    Text("Nearest", style = TextStyle(color = c.onPrimary, fontWeight = FontWeight.Medium, fontSize = 11.sp))
                }
            }
        }
        Spacer(GlanceModifier.height(4.dp))
        group.forEach { e -> times.getValue(e).forEach { DepartureRow(e, it, now) } }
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
private fun DepartureRow(e: Entry, d: DirTimes, now: Long, short: Boolean = false) {
    val up = upcoming(d, now)
    val narrow = LocalSize.current.width < NARROW_WIDTH
    // Live times are in the accent colour, timetable-only times are muted.
    val live = GlanceTheme.colors.primary
    val muted = GlanceTheme.colors.onSurfaceVariant
    fun tint(dep: Departure) = if (dep.realtime) live else muted
    Row(GlanceModifier.fillMaxWidth().height(if (short) COMPACT_ROW_HEIGHT else 32.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(
            GlanceModifier.size(if (narrow) 34.dp else 40.dp, 24.dp).background(lineColor(e.line, e.type)).cornerRadius(6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(e.line, style = TextStyle(color = ColorProvider(Color.White), fontWeight = FontWeight.Bold, fontSize = 13.sp), maxLines = 1)
        }
        Spacer(GlanceModifier.width(if (narrow) 6.dp else 12.dp))
        if (!narrow) Text("to ", style = TextStyle(color = muted, fontSize = 15.sp))
        Text(d.towards, GlanceModifier.defaultWeight(), TextStyle(color = GlanceTheme.colors.onSurface, fontSize = if (narrow) 13.sp else 15.sp), maxLines = 1)
        // Fixed-width columns keep the minutes aligned down the widget: the next departure large, the two after it small.
        val minutesBox = if (narrow) GlanceModifier.padding(start = 4.dp) else GlanceModifier.width(44.dp)
        Box(minutesBox, contentAlignment = Alignment.CenterEnd) {
            val dep = up.firstOrNull()
            val m = dep?.let { minutes(it.at, now) }
            Text(if (m == null) "–" else if (m == 0) "now" else "$m", style = TextStyle(
                color = if (dep == null) muted else tint(dep), fontWeight = FontWeight.Bold, fontSize = if (narrow) 17.sp else 20.sp), maxLines = 1)
        }
        if (!narrow) Row(GlanceModifier.width(56.dp), horizontalAlignment = Alignment.End) {
            up.drop(1).forEach { dep ->
                Text("  ${minutes(dep.at, now)}", style = TextStyle(color = tint(dep), fontWeight = FontWeight.Medium, fontSize = 14.sp))
            }
        }
    }
}
