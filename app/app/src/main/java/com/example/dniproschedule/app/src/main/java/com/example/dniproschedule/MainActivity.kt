package com.example.dniproschedule

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

data class OutageSlot(
    val startMinutes: Int,
    val endMinutes: Int,
    val label: String
)

data class AppSettings(
    val selectedGroup: String? = null,
    val notificationsEnabled: Boolean = true,
    val leadTimeMinutes: Int = 30
)

class PrefsManager(context: Context) {
    private val prefs = context.getSharedPreferences("dnipro_schedule_prefs", Context.MODE_PRIVATE)

    fun loadSettings(): AppSettings = AppSettings(
        selectedGroup = prefs.getString("selected_group", null),
        notificationsEnabled = prefs.getBoolean("notifications_enabled", true),
        leadTimeMinutes = prefs.getInt("lead_time_minutes", 30)
    )

    fun saveGroup(group: String) {
        prefs.edit().putString("selected_group", group).apply()
    }

    fun saveNotificationsEnabled(enabled: Boolean) {
        prefs.edit().putBoolean("notifications_enabled", enabled).apply()
    }

    fun saveLeadTimeMinutes(minutes: Int) {
        prefs.edit().putInt("lead_time_minutes", minutes).apply()
    }

    fun saveCachedSlots(group: String, slots: List<OutageSlot>) {
        val arr = JSONArray()
        slots.forEach { slot ->
            arr.put(
                JSONObject().apply {
                    put("start", slot.startMinutes)
                    put("end", slot.endMinutes)
                    put("label", slot.label)
                }
            )
        }
        prefs.edit()
            .putString("cached_group", group)
            .putString("cached_slots_json", arr.toString())
            .putLong("last_updated_ms", System.currentTimeMillis())
            .apply()
    }

    fun loadCachedSlots(group: String): Pair<List<OutageSlot>, Long?> {
        val cachedGroup = prefs.getString("cached_group", null)
        val rawJson = prefs.getString("cached_slots_json", null) ?: return emptyList<OutageSlot>() to null
        val updatedAt = prefs.getLong("last_updated_ms", -1L).takeIf { it > 0L }
        if (cachedGroup != group) return emptyList<OutageSlot>() to updatedAt

        val arr = JSONArray(rawJson)
        val result = mutableListOf<OutageSlot>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            result.add(
                OutageSlot(
                    startMinutes = obj.getInt("start"),
                    endMinutes = obj.getInt("end"),
                    label = obj.getString("label")
                )
            )
        }
        return result.sortedBy { it.startMinutes } to updatedAt
    }
}

class ScheduleRepository {
    private val url = "https://dnipro.energy-ua.info/"
    private val timeRangeRegex = Regex("""\b([01]\d|2[0-3]):([0-5]\d)\s*[-–—]\s*([01]\d|2[0-3]):([0-5]\d)\b""")
    private val groupRegex = Regex("""(?:група|группа|черга|очередь)?\s*([1-6]\.[1-2]|[1-6])\b""", RegexOption.IGNORE_CASE)

    suspend fun fetchGroupsAndSlots(): Result>> = withContext(Dispatchers.IO) {
        runCatching {
            val doc = Jsoup.connect(url)
                .userAgent("Mozilla/5.0 (Android 15; Mobile; rv:130.0) Gecko/130.0 Firefox/130.0")
                .timeout(12_000)
                .get()

            val groupedSlots = mutableMapOf<String, MutableList<OutageSlot>>()
            val candidates = doc.select("tr, li, .card, .group, .schedule, section, article, div")
                .filter { el ->
                    val text = el.ownText().ifBlank { el.text() }
                    text.length in 5..400 && timeRangeRegex.containsMatchIn(text)
                }

            for (el in candidates) {
                val contextText = listOfNotNull(
                    el.text(),
                    el.parent()?.text()?.take(200)
                ).joinToString(" ")

                val groupMatch = groupRegex.find(contextText) ?: continue
                val groupName = "Група ${groupMatch.groupValues[1].trim()}"
                val slots = extractSlots(el.text())

                if (slots.isNotEmpty()) {
                    val target = groupedSlots.getOrPut(groupName) { mutableListOf() }
                    slots.forEach { slot ->
                        if (target.none { it.startMinutes == slot.startMinutes && it.endMinutes == slot.endMinutes }) {
                            target.add(slot)
                        }
                    }
                }
            }

            if (groupedSlots.isEmpty()) {
                error("Не удалось распознать группы и интервалы со страницы dnipro.energy-ua.info.")
            }

            groupedSlots.mapValues { (_, list) -> list.sortedBy { it.startMinutes } }
        }
    }

    private fun extractSlots(text: String): List<OutageSlot> =
        timeRangeRegex.findAll(text).mapNotNull { m ->
            val start = m.groupValues[1].toInt() * 60 + m.groupValues[2].toInt()
            val end = m.groupValues[3].toInt() * 60 + m.groupValues[4].toInt()
            if (end <= start) return@mapNotNull null

            OutageSlot(
                startMinutes = start,
                endMinutes = end,
                label = "${m.groupValues[1]}:${m.groupValues[2]}–${m.groupValues[3]}:${m.groupValues[4]}"
            )
        }.toList()
}

object OutageNotificationScheduler {
    const val CHANNEL_ID = "dnipro_outage_alerts"

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Попередження про відключення світла",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Сповіщення за обраний час до початку відключення"
        }
        manager.createNotificationChannel(channel)
    }

    fun scheduleForSlots(
        context: Context,
        group: String,
        slots: List<OutageSlot>,
        enabled: Boolean,
        leadTimeMinutes: Int
    ) {
        val workManager = WorkManager.getInstance(context)
        workManager.cancelAllWorkByTag("outage_alert")
        if (!enabled || slots.isEmpty()) return

        ensureChannel(context)
        val now = LocalDateTime.now()
        val zone = ZoneId.systemDefault()

        slots.forEachIndexed { index, slot ->
            val outageStart = LocalDateTime.of(LocalDate.now(), LocalTime.of(slot.startMinutes / 60, slot.startMinutes % 60))
            val notifyAt = outageStart.minusMinutes(leadTimeMinutes.toLong())

            if (notifyAt.isAfter(now)) {
                val delayMs = notifyAt.atZone(zone).toInstant().toEpochMilli() -
                    now.atZone(zone).toInstant().toEpochMilli()

                val request = OneTimeWorkRequestBuilder<OutageAlertWorker>()
                    .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                    .addTag("outage_alert")
                    .setInputData(
                        workDataOf(
                            "title" to "$group: відключення через $leadTimeMinutes хв",
                            "text" to "Інтервал: ${slot.label}",
                            "notif_id" to (2000 + index)
                        )
                    )
                    .build()

                workManager.enqueueUniqueWork("outage_alert_$index", ExistingWorkPolicy.REPLACE, request)
            }
        }
    }
}

class OutageAlertWorker(
    appContext: Context,
    params: WorkerParameters
) : Worker(appContext, params) {
    override fun doWork(): Result {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                applicationContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return Result.success()
        }

        OutageNotificationScheduler.ensureChannel(applicationContext)
        val title = inputData.getString("title") ?: "Відключення електроенергії"
        val text = inputData.getString("text") ?: ""
        val notifId = inputData.getInt("notif_id", 2001)

        val notification = NotificationCompat.Builder(applicationContext, OutageNotificationScheduler.CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(text)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .build()

        NotificationManagerCompat.from(applicationContext).notify(notifId, notification)
        return Result.success()
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    ScheduleAppScreen()
                }
            }
        }
    }
}

@Composable
fun ScheduleAppScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { PrefsManager(context) }
    val repository = remember { ScheduleRepository() }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {}

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    var settings by remember { mutableStateOf(prefs.loadSettings()) }
    var availableGroups by remember { mutableStateOf(listOf("Група 1", "Група 2", "Група 3", "Група 4", "Група 5", "Група 6")) }
    var slots by remember { mutableStateOf<List<OutageSlot>>(emptyList()) }
    var lastUpdatedMs by remember { mutableStateOf<Long?>(null) }
    var isLoading by remember { mutableStateOf(false) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var isPickingGroup by remember { mutableStateOf(settings.selectedGroup == null) }

    fun refreshSchedule(targetGroup: String?) {
        scope.launch {
            isLoading = true
            statusMessage = null

            if (targetGroup != null) {
                val (cached, cachedTime) = prefs.loadCachedSlots(targetGroup)
                if (cached.isNotEmpty()) {
                    slots = cached
                    lastUpdatedMs = cachedTime
                }
            }

            val result = repository.fetchGroupsAndSlots()
            result.onSuccess { map ->
                if (map.isNotEmpty()) {
                    availableGroups = map.keys.sorted()
                }
                val activeGroup = targetGroup ?: settings.selectedGroup
                if (activeGroup != null) {
                    val groupSlots = map[activeGroup].orEmpty()
                    slots = groupSlots
                    prefs.saveCachedSlots(activeGroup, groupSlots)
                    lastUpdatedMs = System.currentTimeMillis()
                    OutageNotificationScheduler.scheduleForSlots(
                        context = context,
                        group = activeGroup,
                        slots = groupSlots,
                        enabled = settings.notificationsEnabled,
                        leadTimeMinutes = settings.leadTimeMinutes
                    )
                }
            }.onFailure { err ->
                statusMessage = err.message ?: "Помилка оновлення"
            }

            isLoading = false
        }
    }

    LaunchedEffect(settings.selectedGroup) {
        if (settings.selectedGroup != null) {
            refreshSchedule(settings.selectedGroup)
        }
    }

    if (isPickingGroup || settings.selectedGroup == null) {
        GroupPickerView(
            groups = availableGroups,
            currentGroup = settings.selectedGroup,
            onSelectGroup = { chosen ->
                prefs.saveGroup(chosen)
                settings = settings.copy(selectedGroup = chosen)
                isPickingGroup = false
                refreshSchedule(chosen)
            }
        )
        return
    }

    val activeGroup = settings.selectedGroup!!
    val nowMinutes = remember(slots, isLoading) {
        val now = LocalTime.now()
        now.hour * 60 + now.minute
    }
    val currentOutage = slots.firstOrNull { nowMinutes in it.startMinutes until it.endMinutes }
    val nextOutage = slots.firstOrNull { it.startMinutes > nowMinutes }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = activeGroup,
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { refreshSchedule(activeGroup) }) {
                        Text("Оновити")
                    }
                    TextButton(onClick = { isPickingGroup = true }) {
                        Text("Змінити")
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = if (currentOutage != null)
                        MaterialTheme.colorScheme.errorContainer
                    else
                        MaterialTheme.colorScheme.primaryContainer
                )
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = if (currentOutage != null) "Зараз відключення" else "Світло за графіком є",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = when {
                            currentOutage != null -> "Увімкнення о ${formatMinutes(currentOutage.endMinutes)}"
                            nextOutage != null -> "Наступне відключення: ${nextOutage.label}"
                            else -> "На сьогодні запланованих відключень немає"
                        },
                        style = MaterialTheme.typography.bodyLarge
                    )
                    lastUpdatedMs?.let { ts ->
                        val fmt = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault())
                        Text(
                            text = "Оновлено: ${fmt.format(Instant.ofEpochMilli(ts))}",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }

        item {
            Card {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Сповіщення",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                        Switch(
                            checked = settings.notificationsEnabled,
                            onCheckedChange = { enabled ->
                                prefs.saveNotificationsEnabled(enabled)
                                settings = settings.copy(notificationsEnabled = enabled)
                                OutageNotificationScheduler.scheduleForSlots(
                                    context = context,
                                    group = activeGroup,
                                    slots = slots,
                                    enabled = enabled,
                                    leadTimeMinutes = settings.leadTimeMinutes
                                )
                            }
                        )
                    }

                    if (settings.notificationsEnabled) {
                        Text(
                            text = "Попереджати за:",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(15, 30, 60).forEach { mins ->
                                FilterChip(
                                    selected = settings.leadTimeMinutes == mins,
                                    onClick = {
                                        prefs.saveLeadTimeMinutes(mins)
                                        settings = settings.copy(leadTimeMinutes = mins)
                                        OutageNotificationScheduler.scheduleForSlots(
                                            context = context,
                                            group = activeGroup,
                                            slots = slots,
                                            enabled = true,
                                            leadTimeMinutes = mins
                                        )
                                    },
                                    label = { Text("$mins хв") }
                                )
                            }
                        }
                    }
                }
            }
        }

        if (isLoading) {
            item {
                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
        }

        statusMessage?.let { msg ->
            item {
                Text(
                    text = msg,
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        item {
            Text(
                text = "Інтервали на день",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold
            )
        }

        if (slots.isEmpty() && !isLoading) {
            item {
                Text(
                    text = "Дані ще не завантажені. Натисніть «Оновити» або перевірте розбір сторінки.",
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        } else {
            items(slots) { slot ->
                Card {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(text = slot.label, fontWeight = FontWeight.Medium)
                        Text(
                            text = if (nowMinutes in slot.startMinutes until slot.endMinutes) "Активний" else "Заплановано",
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun GroupPickerView(
    groups: List<String>,
    currentGroup: String?,
    onSelectGroup: (String) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "Оберіть вашу групу",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "Додаток запам'ятає вибір і одразу відкриватиме ваш графік.",
            style = MaterialTheme.typography.bodyMedium
        )
        Spacer(modifier = Modifier.height(4.dp))

        groups.forEach { group ->
            val selected = group == currentGroup
            Button(
                onClick = { onSelectGroup(group) },
                modifier = Modifier.fillMaxWidth(),
                colors = if (selected) ButtonDefaults.buttonColors() else ButtonDefaults.filledTonalButtonColors()
            ) {
                Text(text = group, modifier = Modifier.padding(vertical = 4.dp))
            }
        }
    }
}

private fun formatMinutes(totalMinutes: Int): String {
    val h = (totalMinutes / 60).toString().padStart(2, '0')
    val m = (totalMinutes % 60).toString().padStart(2, '0')
    return "$h:$m"
}
