package dev.reelisle.model

import java.time.LocalDate
import java.time.ZoneId

data class SearchSyntaxError(val token: String, val position: Int, val message: String)

data class ParsedSearch(
    val filter: AssetFilter,
    val errors: List<SearchSyntaxError> = emptyList(),
    /** Human-readable conditions for chips/help. */
    val conditions: List<String> = emptyList(),
)

/**
 * Search syntax parser (optimization loop).
 *
 * Supported: tag:旅行 -tag:截图 rating:>=4 rating:3 type:video|image|gif
 * color:red fav:true ext:jpg size:>10MB size:1MB..100MB album:假期
 * date:2026-01-01..2026-06-30 date:2026 taken:2026-05 folder:旅行/日本
 * "quoted phrase" and plain keywords. Unknown/invalid tokens degrade to
 * keywords and are reported in [ParsedSearch.errors] with their position,
 * never blocking the search.
 */
object SearchSyntax {
    val helpLines = listOf(
        "tag:旅行", "-tag:截图", "rating:>=4", "type:video", "color:red",
        "fav:true", "ext:jpg", "size:>10MB", "album:假期",
        "date:2026-01-01..2026-06-30", "folder:旅行/日本", "\"完整短语\"",
    )

    private val colors = setOf("red", "orange", "yellow", "green", "blue", "purple", "gray")
    private val knownKeys = setOf(
        "tag", "rating", "type", "color", "fav", "favorite", "ext", "size",
        "album", "date", "taken", "folder", "root",
    )

    fun parse(input: String, base: AssetFilter = AssetFilter()): ParsedSearch {
        var filter = base.copy(query = "")
        val keywords = ArrayList<String>()
        val errors = ArrayList<SearchSyntaxError>()
        val conditions = ArrayList<String>()
        for ((token, pos) in tokenize(input)) {
            val negated = token.startsWith("-") && token.length > 1
            val body = if (negated) token.drop(1) else token
            val colon = body.indexOf(':')
            if (colon <= 0) {
                keywords.add(token)
                continue
            }
            val key = body.substring(0, colon).lowercase()
            val value = body.substring(colon + 1).trim().trim('"')
            if (key !in knownKeys || value.isEmpty()) {
                errors.add(SearchSyntaxError(token, pos, "未知搜索条件，已按关键词搜索"))
                keywords.add(token)
                continue
            }
            fun fail(message: String) {
                errors.add(SearchSyntaxError(token, pos, message))
                keywords.add(token)
            }
            if (negated && key != "tag") {
                fail("否定只支持 -tag:，已按关键词搜索")
                continue
            }
            when (key) {
                "tag" -> {
                    filter = if (negated) {
                        filter.copy(tagsNone = filter.tagsNone + value)
                    } else {
                        filter.copy(tagsAll = filter.tagsAll + value)
                    }
                    conditions.add(if (negated) "排除标签 $value" else "标签 $value")
                }
                "rating" -> {
                    val m = Regex("""^(>=|<=|>|<|=)?([0-5])$""").matchEntire(value)
                    if (m == null) fail("评分应为 rating:>=4 这类 0-5 数字") else {
                        val n = m.groupValues[2].toInt()
                        filter = when (m.groupValues[1]) {
                            ">=" -> filter.copy(minRating = maxOf(filter.minRating, n))
                            ">" -> filter.copy(minRating = maxOf(filter.minRating, n + 1))
                            "<=" -> filter.copy(maxRating = n)
                            "<" -> filter.copy(maxRating = n - 1)
                            else -> filter.copy(minRating = n, maxRating = n)
                        }
                        conditions.add("评分 $value")
                    }
                }
                "type" -> {
                    val v = value.lowercase()
                    if (v !in setOf("image", "video", "gif")) fail("类型应为 image/video/gif") else {
                        filter = filter.copy(mediaType = v); conditions.add("类型 $v")
                    }
                }
                "color" -> {
                    val v = value.lowercase()
                    if (v !in colors) fail("颜色应为 ${colors.joinToString("/")}") else {
                        filter = filter.copy(colorLabel = v); conditions.add("颜色 $v")
                    }
                }
                "fav", "favorite" -> {
                    when (value.lowercase()) {
                        "true", "1", "yes", "是" -> {
                            filter = filter.copy(favoriteOnly = true)
                            conditions.add("仅收藏")
                        }
                        "false", "0", "no", "否" -> {
                            filter = filter.copy(favoriteOnly = false)
                            conditions.add("不限收藏")
                        }
                        else -> fail("收藏应为 fav:true 或 fav:false")
                    }
                }
                "ext" -> {
                    filter = filter.copy(ext = value.lowercase().trimStart('.'))
                    conditions.add("扩展名 ${filter.ext}")
                }
                "size" -> {
                    val range = parseSizeRange(value)
                    if (range == null) fail("大小应为 size:>10MB 或 size:1MB..100MB") else {
                        filter = filter.copy(
                            minSizeBytes = range.first ?: filter.minSizeBytes,
                            maxSizeBytes = range.second ?: filter.maxSizeBytes,
                        )
                        conditions.add("大小 $value")
                    }
                }
                "album" -> {
                    filter = filter.copy(albumName = value)
                    conditions.add("相册 $value")
                }
                "date", "taken" -> {
                    val range = parseDateRange(value)
                    if (range == null) fail("日期应为 date:2026-01-01..2026-06-30") else {
                        filter = filter.copy(takenFromMs = range.first, takenToMs = range.second)
                        conditions.add("拍摄日期 $value")
                    }
                }
                "folder", "root" -> {
                    filter = filter.copy(folderPrefix = value)
                    conditions.add("文件夹 $value")
                }
            }
        }
        filter = filter.copy(query = keywords.joinToString(" "))
        return ParsedSearch(filter, errors, conditions)
    }

    /** Tokens with start positions; double-quoted phrases stay whole. */
    fun tokenize(input: String): List<Pair<String, Int>> {
        val out = ArrayList<Pair<String, Int>>()
        var i = 0
        while (i < input.length) {
            while (i < input.length && input[i].isWhitespace()) i++
            if (i >= input.length) break
            val start = i
            if (input[i] == '"') {
                i++
                while (i < input.length && input[i] != '"') i++
                if (i < input.length) i++
                out.add(input.substring(start, i).trim('"') to start)
            } else {
                while (i < input.length && !input[i].isWhitespace()) {
                    if (input[i] == '"' && i > start && input[i - 1] == ':') {
                        // key:"带 空格的值" stays one token.
                        i++
                        while (i < input.length && input[i] != '"') i++
                        if (i < input.length) i++
                        break
                    }
                    i++
                }
                out.add(input.substring(start, i) to start)
            }
        }
        return out
    }

    private fun parseSize(text: String): Long? {
        val m = Regex("""(?i)^([0-9]+(?:\.[0-9]+)?)\s*(B|KB|MB|GB|TB)?$""")
            .matchEntire(text.trim()) ?: return null
        val mult = when (m.groupValues[2].uppercase()) {
            "KB" -> 1024L; "MB" -> 1024L * 1024; "GB" -> 1024L * 1024 * 1024
            "TB" -> 1024L * 1024 * 1024 * 1024; else -> 1L
        }
        return (m.groupValues[1].toDouble() * mult).toLong()
    }

    private fun parseSizeRange(value: String): Pair<Long?, Long?>? {
        if (".." in value) {
            val (a, b) = value.split("..", limit = 2)
            val lo = if (a.isBlank()) null else parseSize(a) ?: return null
            val hi = if (b.isBlank()) null else parseSize(b) ?: return null
            if (lo != null && hi != null && lo > hi) return null
            if (lo == null && hi == null) return null
            return lo to hi
        }
        val op = listOf(">=", "<=", ">", "<").firstOrNull { value.startsWith(it) }
        val size = parseSize(if (op != null) value.drop(op.length) else value) ?: return null
        return when (op) {
            ">=" -> size to null
            ">" -> (size + 1) to null
            "<=" -> null to size
            "<" -> null to (size - 1)
            else -> size to size
        }
    }

    private fun parseDateRange(value: String): Pair<Long, Long>? {
        fun dayStart(text: String): Long? = try {
            val date = when {
                Regex("""\d{4}""").matches(text) -> LocalDate.of(text.toInt(), 1, 1)
                Regex("""\d{4}-\d{2}""").matches(text) ->
                    LocalDate.parse("$text-01")
                else -> LocalDate.parse(text)
            }
            date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        } catch (e: Exception) {
            null
        }
        fun dayEndExclusive(text: String): Long? = try {
            val date = when {
                Regex("""\d{4}""").matches(text) -> LocalDate.of(text.toInt() + 1, 1, 1)
                Regex("""\d{4}-\d{2}""").matches(text) ->
                    LocalDate.parse("$text-01").plusMonths(1)
                else -> LocalDate.parse(text).plusDays(1)
            }
            date.atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
        } catch (e: Exception) {
            null
        }
        if (".." in value) {
            val (a, b) = value.split("..", limit = 2)
            val from = if (a.isBlank()) 0L else dayStart(a) ?: return null
            val to = if (b.isBlank()) Long.MAX_VALUE else dayEndExclusive(b) ?: return null
            if (from >= to) return null
            return from to to
        }
        val from = dayStart(value) ?: return null
        val to = dayEndExclusive(value) ?: return null
        return from to to
    }
}
