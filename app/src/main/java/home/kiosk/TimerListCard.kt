package home.kiosk

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import org.json.JSONObject

// timer_list supported_features bits (homeassistant/components/timer_list/const.py)
const val TL_CREATE = 1
const val TL_PAUSE = 2
const val TL_CANCEL = 4
const val TL_ADD_TIME = 8
const val TL_REMOVE = 16

/** How long a finished timer stays on the card, as in HA's frontend. */
const val FINISHED_VISIBLE_MS = 5 * 60 * 1000L

/** One timer from `timer_list/item/subscribe`; times are epoch ms, durations seconds. */
data class ListTimer(
    val id: String,
    val name: String?,
    val status: String,
    val createdDuration: Double,
    val totalDuration: Double,
    val finishesAt: Long?,
    val endedAt: Long?,
    val pausedRemaining: Double?,
)

fun parseListTimer(json: JSONObject): ListTimer = ListTimer(
    id = json.optString("timer_id"),
    name = if (json.isNull("name")) null else json.optString("name").takeIf { it.isNotBlank() },
    status = json.optString("status"),
    createdDuration = json.optDouble("created_duration", 0.0),
    totalDuration = json.optDouble("total_duration", 0.0),
    finishesAt = if (json.isNull("finishes_at")) null else parseIso(json.optString("finishes_at"))?.time,
    endedAt = if (json.isNull("ended_at")) null else parseIso(json.optString("ended_at"))?.time,
    pausedRemaining = if (json.isNull("paused_remaining")) null else json.optDouble("paused_remaining"),
)

/**
 * Folds one event into the timer list, like the frontend's applyTimerListMessage: `timers` is a full snapshot,
 * `change` removes (`removed`) or replaces/appends by timer_id.
 */
fun applyTimerListMessage(list: List<ListTimer>, event: JSONObject): List<ListTimer> = when (event.optString("type")) {
    "timers" -> (event.optJSONArray("timers")?.objects().orEmpty()).map { parseListTimer(it) }
    "change" -> event.optJSONObject("timer")?.let { raw ->
        val timer = parseListTimer(raw)
        when {
            event.optString("event_type") == "removed" -> list.filter { it.id != timer.id }
            list.any { it.id == timer.id } -> list.map { if (it.id == timer.id) timer else it }
            else -> list + timer
        }
    } ?: list
    else -> list
}

/** Seconds left: active counts down to finishes_at, paused is frozen, anything else is 0. */
fun timerRemaining(t: ListTimer, nowMs: Long): Double = when (t.status) {
    "active" -> t.finishesAt?.let { maxOf(0.0, (it - nowMs) / 1000.0) } ?: 0.0
    "paused" -> t.pausedRemaining ?: 0.0
    else -> 0.0
}

/** Active, paused, and finished within the last five minutes; cancelled timers are hidden. */
fun timerVisible(t: ListTimer, nowMs: Long): Boolean = when (t.status) {
    "active", "paused" -> true
    "finished" -> t.endedAt?.let { nowMs - it < FINISHED_VISIBLE_MS } ?: true
    else -> false
}

private val STATUS_ORDER = mapOf("finished" to 0, "active" to 1, "paused" to 2)

/** Finished first, then active, then paused; soonest first within each. */
fun sortTimers(timers: List<ListTimer>, nowMs: Long): List<ListTimer> =
    timers.sortedWith(compareBy<ListTimer> { STATUS_ORDER[it.status] ?: 3 }.thenBy { timerRemaining(it, nowMs) })

/** 59 → "0:59", 3725 → "1:02:05"; fractions round up, so a timer never shows 0:00 while running. */
fun formatTimerRemaining(seconds: Double): String = clock(kotlin.math.ceil(seconds).toInt().coerceAtLeast(0))

/** The timer's name, or its created duration in words ("1 hour 5 minutes"). */
fun timerDisplayName(t: ListTimer): String = t.name ?: durationWords(t.createdDuration)

fun durationWords(seconds: Double): String {
    val total = Math.round(seconds).toInt().coerceAtLeast(0)
    fun part(n: Int, unit: String) = if (n == 0) null else "$n $unit" + if (n == 1) "" else "s"
    return listOfNotNull(part(total / 3600, "hour"), part(total / 60 % 60, "minute"), part(total % 60, "second"))
        .joinToString(" ").ifEmpty { "0 seconds" }
}

@Composable
fun TimerListCard(card: JSONObject, ctx: CardContext) {
    val id = card.optString("entity")
    val entity = ctx.states[id]
    val history = remember(id) { arrayListOf<ListTimer>() }
    val timers = rememberSubscription(id, "timer_list/item/subscribe", { put("entity_id", id) }) { event ->
        val next = applyTimerListMessage(history.toList(), event)
        history.clear(); history.addAll(next)
        next
    }
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { now = System.currentTimeMillis(); delay(1_000) } }
    var creating by remember { mutableStateOf(false) }

    val features = entity?.attributes?.optLong("supported_features") ?: 0L
    fun can(flag: Int) = features and flag.toLong() != 0L
    fun act(service: String, timer: ListTimer, extra: JSONObject.() -> Unit = {}) =
        ctx.call("timer_list", service, listOf(id), JSONObject().put("timer_id", timer.id).apply(extra))

    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(24.dp)).background(CardBg).padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                card.optString("title").ifEmpty { entity?.name ?: "Timers" }, color = Color.White, fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f),
            )
            if (can(TL_CREATE) && !card.optBoolean("hide_create", false)) {
                TextButton(onClick = { creating = true }) { Text("ADD TIMER", color = Amber) }
            }
        }
        val shown = timers?.filter { timerVisible(it, now) }?.let { sortTimers(it, now) }
        when {
            entity?.unavailable == true -> Text("Unavailable", color = TextDim, fontSize = 14.sp)
            shown == null -> Text("Loading…", color = TextDim, fontSize = 14.sp)
            shown.isEmpty() -> Text("No active timers", color = TextDim, fontSize = 14.sp, modifier = Modifier.padding(top = 4.dp))
            else -> shown.forEach { t ->
                val left = timerRemaining(t, now)
                val finished = t.status == "finished"
                val paused = t.status == "paused"
                Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                formatTimerRemaining(left), fontSize = 32.sp, fontWeight = FontWeight.SemiBold,
                                color = if (finished) Amber else Color.White, maxLines = 1,
                            )
                            Text(
                                timerDisplayName(t) + if (paused) " (paused)" else if (finished) " (finished)" else "",
                                color = TextDim, fontSize = 14.sp, maxLines = 1,
                            )
                        }
                        if (can(TL_ADD_TIME) && !finished) {
                            TextButton(onClick = { act("add_time", t) { put("duration", JSONObject().put("minutes", 1)) } }) { Text("+1:00", color = Amber) }
                        }
                        if (can(TL_PAUSE) && !finished) {
                            RoundButton(if (paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause, Chip, Amber, 40) {
                                act(if (paused) "unpause_timer" else "pause_timer", t)
                            }
                        }
                        if (finished && can(TL_REMOVE)) RoundButton(Icons.Rounded.Close, Chip, Color.White, 40) { act("remove_timer", t) }
                        else if (!finished && can(TL_CANCEL)) RoundButton(Icons.Rounded.Close, Chip, Color.White, 40) { act("cancel_timer", t) }
                    }
                    val fraction = if (finished || t.totalDuration <= 0) 0f else (left / t.totalDuration).coerceIn(0.0, 1.0).toFloat()
                    Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(50)).background(Chip)) {
                        Box(Modifier.fillMaxWidth(fraction).fillMaxHeight().background(Amber))
                    }
                }
            }
        }
    }

    if (creating) CreateTimerDialog(
        onCreate = { name, h, m, s ->
            creating = false
            val data = JSONObject().put("duration", JSONObject().put("hours", h).put("minutes", m).put("seconds", s))
            if (name.isNotBlank()) data.put("name", name.trim())
            ctx.call("timer_list", "create_timer", listOf(id), data)
        },
        onDismiss = { creating = false },
    )
}

@Composable
private fun CreateTimerDialog(onCreate: (String, Int, Int, Int) -> Unit, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var h by remember { mutableStateOf("0") }
    var m by remember { mutableStateOf("5") }
    var s by remember { mutableStateOf("0") }
    val hours = h.toIntOrNull() ?: 0; val minutes = m.toIntOrNull() ?: 0; val seconds = s.toIntOrNull() ?: 0
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add timer") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(name, { name = it }, label = { Text("Name (optional)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(Triple("Hours", h, { v: String -> h = v.filter(Char::isDigit).take(2) }),
                        Triple("Minutes", m, { v: String -> m = v.filter(Char::isDigit).take(3) }),
                        Triple("Seconds", s, { v: String -> s = v.filter(Char::isDigit).take(3) })).forEach { (label, value, set) ->
                        OutlinedTextField(
                            value, set, label = { Text(label) }, singleLine = true, modifier = Modifier.weight(1f),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        )
                    }
                }
            }
        },
        confirmButton = { TextButton(enabled = hours + minutes + seconds > 0, onClick = { onCreate(name, hours, minutes, seconds) }) { Text("START") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("CANCEL") } },
    )
}
