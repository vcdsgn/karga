package com.karga.android.debug

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.dp
import com.karga.android.theme.KargaShapes
import com.karga.android.theme.KargaTokenColors
import com.karga.android.theme.KargaTokenType
import com.karga.android.ui.karga.chat.KargaAssistantMessage
import com.karga.android.ui.karga.chat.KargaChatTopBar
import com.karga.android.ui.karga.chat.KargaComposer
import com.karga.android.ui.karga.chat.KargaDataCard
import com.karga.android.ui.karga.chat.KargaDataHeader
import com.karga.android.ui.karga.chat.KargaDataLink
import com.karga.android.ui.karga.chat.KargaDataTable
import com.karga.android.ui.karga.chat.KargaDonut
import com.karga.android.ui.karga.chat.KargaLineChart
import com.karga.android.ui.karga.kit.KargaTopBar

/** The six Flow 28–29 frames: the table in chat, the inventory, the retention columns, the breakdown, the trend, and the daily values. */
internal enum class DataFrame { TableInChat, Inventory, Retention, Breakdown, Trend, Daily, ReplyTableWide }

internal val STORAGE_ROWS = listOf(
    listOf("Atlas", "480", "40%"), listOf("Orion", "360", "30%"), listOf("Lyra", "240", "20%"),
)
internal val INVENTORY_ROWS = STORAGE_ROWS + listOf(
    listOf("Vega", "48", "4%"), listOf("Mira", "24", "2%"), listOf("Deneb", "12", "1%"), listOf("Rigel", "9", "0.75%"),
    listOf("Ceres", "9", "0.75%"), listOf("Sol", "6", "0.5%"), listOf("Io", "6", "0.5%"), listOf("Pavo", "3", "0.25%"), listOf("Nova", "3", "0.25%"),
)
internal val RETENTION_ROWS = listOf(
    listOf("Atlas", "30 days", "02:00"), listOf("Orion", "30 days", "02:07"), listOf("Lyra", "30 days", "02:14"),
    listOf("Vega", "14 days", "02:21"), listOf("Mira", "14 days", "02:28"), listOf("Deneb", "14 days", "02:35"),
    listOf("Rigel", "14 days", "03:42"), listOf("Ceres", "14 days", "03:49"), listOf("Sol", "14 days", "03:56"),
    listOf("Io", "14 days", "03:03"), listOf("Pavo", "14 days", "03:10"), listOf("Nova", "14 days", "03:17"),
)
internal val DAILY_ROWS = listOf(
    listOf("Nov 11", "1020", "—"), listOf("Nov 12", "1050", "+30"), listOf("Nov 13", "1040", "-10"), listOf("Nov 14", "1100", "+60"),
    listOf("Nov 15", "1155", "+55"), listOf("Nov 16", "1140", "-15"), listOf("Nov 17", "1200", "+60"),
)
internal val TREND_VALUES = listOf(1020f, 1050f, 1040f, 1100f, 1155f, 1140f, 1200f)
// DG6 §32: the chart/* series (blue, teal, orange, plum) need their Figma values, which are not readable in this session.
// Figma F29.01 binds Atlas to chart/ocean, Orion to chart/teal, Lyra to chart/clay and Other to chart/plum.
internal val BREAKDOWN = listOf(
    Triple("Atlas", "480 GB", "40%") to KargaTokenColors.chartOcean,
    Triple("Orion", "360 GB", "30%") to KargaTokenColors.chartTeal,
    Triple("Lyra", "240 GB", "20%") to KargaTokenColors.chartClay,
    Triple("Other · 9 servers", "120 GB", "10%") to KargaTokenColors.chartPlum,
)

/** One Flow 28–29 frame: the chat with its chart card, or a full table or breakdown screen. */
@Composable
internal fun DataFlowScene(frame: DataFrame) {
    when (frame) {
        // A reply's own pipe table, wider and longer than the screen: pinned first column, sideways scroll, View all.
        DataFrame.ReplyTableWide -> ChatWith(reply = "Here is the inventory.") {
            KargaAssistantMessage(paragraphs = listOf(WIDE_REPLY_TABLE), onCopy = {}, onRetry = {}, onBranch = {}, onMore = {})
        }
        DataFrame.TableInChat -> ChatWith(reply = "Atlas holds the most backup data.") {
            KargaDataCard {
                KargaDataHeader(label = null, title = "Storage by server", meta = "Top 3 of 12 · 1,200 GB total")
                KargaDataTable(headers = listOf("Server", "Stored (GB)", "Share"), rows = STORAGE_ROWS)
                KargaDataLink(text = "View all 12 servers →", onClick = {})
            }
        }
        DataFrame.Inventory -> ReportScreen {
            KargaDataHeader(label = null, title = "Server inventory", meta = "12 servers · Storage and share")
            KargaDataTable(headers = listOf("Server", "Stored (GB)", "Share"), rows = INVENTORY_ROWS)
            KargaDataLink(text = "Retention columns →", onClick = {})
        }
        DataFrame.Retention -> ReportScreen {
            KargaDataHeader(label = null, title = "Server inventory", meta = "12 servers · Retention and last run")
            KargaDataTable(headers = listOf("Server", "Retention", "Last run"), rows = RETENTION_ROWS)
            KargaDataLink(text = "← Storage columns", onClick = {})
        }
        DataFrame.Daily -> ReportScreen {
            KargaDataHeader(label = null, title = "Backup storage by day", meta = null)
            KargaDataTable(headers = listOf("Date", "Stored (GB)", "Change (GB)"), rows = DAILY_ROWS)
        }
        DataFrame.Breakdown -> ChatWith(reply = "Three servers hold 90% of stored backups.") {
            KargaDataCard {
                KargaDataHeader(label = "CAPACITY MIX / LATEST SNAPSHOT", title = "Share of backup storage", meta = null)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    KargaDonut(shares = BREAKDOWN.map { it.first.third.removeSuffix("%").toFloat() / 100f to it.second }, centre = "1,200 GB", sub = "total stored")
                }
                BREAKDOWN.forEach { (legend, color) ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(10.dp).clip(KargaShapes.pill).background(color, KargaShapes.pill))
                        Spacer(Modifier.size(10.dp))
                        BasicText(legend.first, style = KargaTokenType.body.copy(color = KargaTokenColors.textPrimary))
                        Spacer(Modifier.weight(1f))
                        BasicText("${legend.second}  ${legend.third}", style = KargaTokenType.body.copy(color = KargaTokenColors.textSecondary))
                    }
                }
            }
        }
        DataFrame.Trend -> ChatWith(reply = "Storage rose from 1,020 to 1,200 GB.") {
            KargaDataCard {
                KargaDataHeader(label = "STORAGE TREND / 7 DAYS", title = "Up 180 GB this week", meta = "Nov 15 · 1,155 GB")
                KargaLineChart(values = TREND_VALUES, levels = listOf(1000f, 1100f, 1200f), markedIndex = 4)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    BasicText("Nov 11", style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
                    BasicText("Nov 17", style = KargaTokenType.caption.copy(color = KargaTokenColors.textSecondary))
                }
                KargaDataLink(text = "View daily values →", onClick = {})
            }
        }
    }
}

/** A chat turn with a reply and a card under it, and an idle composer. */
@Composable
private fun ChatWith(reply: String, card: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        KargaChatTopBar(model = "Sonnet 4.5", subtitle = "studio · karga", onMenu = {}, onModel = {}, onNewChat = {})
        Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            KargaAssistantMessage(paragraphs = listOf(reply), onCopy = {}, onRetry = {}, onBranch = {}, onMore = {})
            card()
        }
        KargaComposer(value = "", onValueChange = {}, dictationOn = true, onSend = {}, onDictate = {}, onAttach = {})
    }
}

/** A full table screen: the report's top bar, then the content (read-only). */
@Composable
private fun ReportScreen(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize().background(KargaTokenColors.canvas)) {
        KargaTopBar(title = "Backup report", onBack = {})
        Column(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            content()
        }
    }
}

internal val WIDE_REPLY_TABLE = """
| Server | Stored (GB) | Share | Retention | Last run | Notes |
|---|---|---|---|---|---|
| Atlas | 480 | 40% | 30 days | 02:00 | Nightly full backup to the NAS, weekly copy off site |
| Orion | 360 | 30% | 30 days | 02:07 | — |
| Lyra | 240 | 20% | 30 days | 02:14 | Moved to the new pool in May |
| Vega | 48 | 4% | 14 days | 02:21 | — |
| Mira | 24 | 2% | 14 days | 02:28 | — |
| Deneb | 12 | 1% | 14 days | 02:35 | Paused while the disk is replaced |
| Rigel | 9 | 0.75% | 14 days | 03:42 | — |
| Ceres | 9 | 0.75% | 14 days | 03:49 | — |
""".trimIndent()
