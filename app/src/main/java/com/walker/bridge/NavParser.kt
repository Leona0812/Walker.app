package com.walker.bridge

/**
 * 把 Google 地圖導航通知的文字（例如「50 公尺 · 向右轉進入忠孝東路」）
 * 轉成方向和距離。
 *
 * 方向代碼：'l' 左轉、'r' 右轉、's' 直走、'u' 迴轉、'a' 抵達
 * 距離：公尺，-1 = 不知道
 */
object NavParser {
    private val ARRIVE = listOf("抵達", "目的地", "已到達", "arrive", "Arrive", "destination", "Destination")
    private val UTURN = listOf("迴轉", "掉頭", "U-turn", "U turn", "u-turn", "Make a U")
    private val LEFT = listOf("左轉", "靠左", "向左", "往左", "左側", "左方", "left", "Left")
    private val RIGHT = listOf("右轉", "靠右", "向右", "往右", "右側", "右方", "right", "Right")

    private val DIST = Regex("""(\d+(?:[.,]\d+)?)\s*(公里|km|公尺|m(?!i))""")

    data class Result(val dir: Char, val meters: Int)

    private fun firstPos(text: String, keys: List<String>): Int =
        keys.map { text.indexOf(it) }.filter { it >= 0 }.minOrNull() ?: Int.MAX_VALUE

    fun parse(text: String): Result {
        val dir = when {
            firstPos(text, ARRIVE) != Int.MAX_VALUE -> 'a'
            firstPos(text, UTURN) != Int.MAX_VALUE -> 'u'
            else -> {
                val l = firstPos(text, LEFT)
                val r = firstPos(text, RIGHT)
                when {
                    l == Int.MAX_VALUE && r == Int.MAX_VALUE -> 's'
                    l < r -> 'l'
                    else -> 'r'
                }
            }
        }
        var meters = -1
        DIST.find(text)?.let { m ->
            val v = m.groupValues[1].replace(',', '.').toFloatOrNull() ?: return@let
            meters = if (m.groupValues[2] == "公里" || m.groupValues[2] == "km") (v * 1000).toInt() else v.toInt()
        }
        return Result(dir, meters)
    }

    fun describe(r: Result): String {
        val d = when (r.dir) {
            'l' -> "左轉"; 'r' -> "右轉"; 's' -> "直走"; 'u' -> "迴轉"; 'a' -> "抵達"; else -> "—"
        }
        return if (r.meters >= 0 && r.dir != 'a') "$d（${r.meters} 公尺）" else d
    }
}
