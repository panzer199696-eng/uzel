package ru.uzel.bridge.ui

import android.content.res.Resources
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.uzel.bridge.R
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

// Строки и шаблоны дат — из ресурсов (values/ — английский, values-ru/ — русский).
private val HM = DateTimeFormatter.ofPattern("HH:mm")

val InstrumentRadius = RoundedCornerShape(16.dp)
val InstrumentLargeRadius = RoundedCornerShape(20.dp)

@Composable
fun instrumentBorder(color: Color = MaterialTheme.colorScheme.outlineVariant): BorderStroke =
    BorderStroke(1.dp, color)

/** Язык ресурсов приложения: при выборе языка для УЗЛА он может не совпадать с системным. */
fun Resources.locale(): Locale = configuration.locales[0] ?: Locale.getDefault()

private fun Resources.dateFormat(id: Int) = DateTimeFormatter.ofPattern(getString(id), locale())

fun dayTitle(res: Resources, d: LocalDate): String {
    val today = LocalDate.now()
    val day = d.format(res.dateFormat(R.string.fmt_day))
    return when (d) {
        today -> res.getString(R.string.day_today, day)
        today.minusDays(1) -> res.getString(R.string.day_yesterday, day)
        else -> d.format(res.dateFormat(R.string.fmt_weekday)).replaceFirstChar { it.titlecase(res.locale()) }
    }
}

fun hm(ms: Long): String = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).format(HM)

/** «сегодня 14:32», «вчера 09:10», «21 октября 18:00». */
fun whenText(res: Resources, ms: Long): String {
    val zdt = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault())
    val d = zdt.toLocalDate()
    val today = LocalDate.now()
    val time = zdt.format(HM)
    return when (d) {
        today -> res.getString(R.string.when_today, time)
        today.minusDays(1) -> res.getString(R.string.when_yesterday, time)
        else -> d.format(res.dateFormat(R.string.fmt_day)) + " " + time
    }
}

/** «12 с назад», «5 мин назад». */
fun agoText(res: Resources, ms: Long, now: Long = System.currentTimeMillis()): String {
    val s = ((now - ms) / 1000).coerceAtLeast(0)
    return when {
        s < 5 -> res.getString(R.string.ago_now)
        s < 60 -> res.getString(R.string.ago_seconds, s.toInt())
        s < 3600 -> res.getString(R.string.ago_minutes, (s / 60).toInt())
        else -> res.getString(R.string.ago_hours, (s / 3600).toInt())
    }
}

/** 1 разговор, 2 разговора, 5 разговоров — по правилам языка ресурсов. */
fun Resources.count(id: Int, n: Int): String = getQuantityString(id, n, n)

/** Статус разговора в ядре → по-человечески. */
fun statusLabel(res: Resources, status: String): String = when (status) {
    "open" -> res.getString(R.string.status_open)
    "closed" -> res.getString(R.string.status_closed)
    "thin" -> res.getString(R.string.status_thin)
    "noise" -> res.getString(R.string.status_noise)
    "nlu_failed" -> res.getString(R.string.status_nlu_failed)
    else -> status
}

@Composable
fun SectionHeader(text: String, modifier: Modifier = Modifier, trailing: String? = null) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier.fillMaxWidth().padding(start = 2.dp, end = 2.dp, top = 18.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text.uppercase(),
            style = MaterialTheme.typography.labelMedium.copy(
                fontFamily = FontFamily.Monospace,
                letterSpacing = 1.2.sp,
            ),
            color = scheme.onSurfaceVariant,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.weight(1f),
        )
        if (trailing != null) {
            Surface(
                shape = CircleShape,
                color = scheme.primaryContainer.copy(alpha = 0.55f),
                border = BorderStroke(1.dp, scheme.primary.copy(alpha = 0.35f)),
            ) {
                Text(
                    trailing,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = scheme.primary,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                )
            }
        }
    }
}

/** Приборная плитка с цифрой: батарея кулона, потери, отправлено, очередь. */
@Composable
fun StatTile(
    icon: ImageVector,
    value: String,
    label: String,
    modifier: Modifier = Modifier,
    accent: Color = MaterialTheme.colorScheme.primary,
    progress: Float? = null,
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier = modifier,
        shape = InstrumentRadius,
        color = scheme.surfaceContainer,
        border = instrumentBorder(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = accent.copy(alpha = 0.14f),
                ) {
                    Icon(icon, null, tint = accent, modifier = Modifier.padding(5.dp).size(16.dp))
                }
                Text(
                    label,
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
            Text(
                value,
                style = MaterialTheme.typography.titleLarge.copy(
                    fontFamily = FontFamily.Monospace,
                    fontFeatureSettings = "tnum",
                ),
                fontWeight = FontWeight.Bold,
            )
            if (progress != null) {
                Spacer(Modifier.height(2.dp))
                LinearProgressIndicator(
                    progress = { progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(4.dp),
                    color = accent,
                    trackColor = scheme.surfaceContainerHighest,
                )
            }
        }
    }
}

/** Бейдж направления обязательства («я → Имя» изумрудным / «Имя → я» янтарным) — как в окне ПК. */
@Composable
fun SidePill(text: String, mine: Boolean, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val fg = if (mine) scheme.primary else scheme.tertiary
    val bg = if (mine) scheme.primary.copy(alpha = 0.14f) else scheme.tertiary.copy(alpha = 0.15f)
    val bd = fg.copy(alpha = 0.34f)
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = bg,
        border = BorderStroke(1.dp, bd),
    ) {
        Text(
            text,
            style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
            color = fg,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp),
        )
    }
}

@Composable
fun EmptyState(icon: ImageVector, title: String, text: String, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxWidth().padding(vertical = 12.dp),
        shape = InstrumentRadius,
        color = scheme.surfaceContainerLow,
        border = instrumentBorder(),
    ) {
        Column(
            Modifier.fillMaxWidth().padding(horizontal = 28.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = scheme.primary.copy(alpha = 0.12f),
                border = BorderStroke(1.dp, scheme.primary.copy(alpha = 0.28f)),
            ) {
                Icon(
                    icon, null,
                    tint = scheme.primary,
                    modifier = Modifier.padding(14.dp).size(28.dp),
                )
            }
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            Text(
                text,
                style = MaterialTheme.typography.bodyMedium,
                color = scheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/** Плашка-ошибка («нет связи с ядром») поверх устаревших данных. */
@Composable
fun ErrorBanner(text: String, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = scheme.errorContainer,
        border = BorderStroke(1.dp, scheme.error.copy(alpha = 0.4f)),
    ) {
        Text(
            text,
            color = scheme.onErrorContainer,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
        )
    }
}
