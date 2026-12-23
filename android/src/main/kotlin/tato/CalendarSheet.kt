package tato

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.*
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

@Composable
fun CalendarSheet(vm: LibraryViewModel, close: () -> Unit) {
    val query = vm.query
    val initial = remember {
        val time = query.since.takeIf { it > 0 } ?: vm.cards.firstOrNull()?.video?.sent?.takeIf { it > 0 }
        time?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate() } ?: LocalDate.now()
    }
    var month by remember { mutableStateOf(YearMonth.from(initial)) }
    var range by remember { mutableStateOf(false) }
    var start by remember { mutableStateOf<LocalDate?>(null) }
    val counts by backgroundValue<Map<Int, DayCount>?>(null, month, query) { vm.library.calendar(query, month) }
    Panel("按日期浏览", close) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Tool(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, "上个月") { month = month.minusMonths(1) }
            Text(month.year.toString() + " 年 " + month.monthValue + " 月", Modifier.weight(1f), fontSize = 18.sp)
            Tool(Icons.AutoMirrored.Outlined.KeyboardArrowRight, "下个月") { month = month.plusMonths(1) }
            Tool(Icons.Outlined.DateRange, "日期范围", if (range) Aqua else Hint) {
                range = !range
                start = null
            }
        }
        Row(Modifier.fillMaxWidth()) {
            for (name in "一二三四五六日") Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                Text(name.toString(), color = Hint, fontSize = 12.sp)
            }
        }
        val leading = month.atDay(1).dayOfWeek.value - 1
        for (week in 0 until (leading + month.lengthOfMonth() + 6) / 7) {
            Row(Modifier.fillMaxWidth()) {
                for (column in 0..6) {
                    val index = week * 7 + column - leading + 1
                    if (index !in 1..month.lengthOfMonth()) {
                        Spacer(Modifier.weight(1f))
                        continue
                    }
                    val date = month.atDay(index)
                    val count = counts?.get(index)
                    val current = date == start || (!range && query.since != 0L && date == initial)
                    Column(Modifier.weight(1f).heightIn(min = 52.dp)
                        .background(if (current) Layer else Color.Transparent, RoundedCornerShape(8.dp))
                        .clickable {
                            val first = start
                            if (range && first == null) start = date
                            else {
                                vm.date(minOf(first ?: date, date), maxOf(first ?: date, date))
                                close()
                            }
                        }, horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(index.toString(), color = if (count == null) Hint else Ink)
                        if (count != null) Text(count.fresh.toString() + "/" + count.total, color = Aqua,
                            fontSize = 10.sp, maxLines = 1)
                    }
                }
            }
        }
        Description(when {
            start != null -> "开始日期 " + start.toString() + "，请再选结束日期"
            range -> "请选择日期范围的第一天"
            else -> "下方显示已索引的未看数 / 总数，点击右上角日历图标可选一段时间。"
        })
        Row {
            TextButton(onClick = { month = YearMonth.now() }) { Text("本月") }
            TextButton(onClick = { vm.date(null); close() }) { Text("清除日期") }
        }
    }
}
