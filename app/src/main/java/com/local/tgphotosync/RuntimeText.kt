package com.local.tgphotosync

import android.content.Context
import android.os.Build
import java.time.Month
import java.time.format.TextStyle
import java.util.Locale
import java.util.regex.Pattern

/**
 * 代码里写死的中文提示（同步状态、错误原因、日志说明、配文等）在显示时翻译成当前界面语言。
 *
 * 这些中文同时会写进数据库、参与判断（例如按关键字归类错误），所以生产端一律保持中文原文，
 * 只在显示到屏幕、通知或发往 Telegram 的配文前调用这里。界面是中文时原样返回。
 * 译文表在 assets/i18n/runtime_en.tsv：每行「中文模板<TAB>英文模板」，模板里的 {0}、{1} 是可变内容，
 * 可变内容本身若是中文会再递归翻译。整句对不上时按换行、「 · 」、冒号和句号分段再试，仍对不上的保留原文。
 */
internal object RuntimeText {
    private class Entry(val pattern: Pattern, val english: String, val weight: Int)

    private val HAN = Regex("[\\u3400-\\u9fff]")
    private val PLACEHOLDER = Regex("\\{(\\d+)\\}")
    private val CODE_PREFIX = Regex("^((?:\\[[A-Z0-9-]+\\]\\s*)+)(.+)$", RegexOption.DOT_MATCHES_ALL)
    private val FULL_DATE = Regex("(\\d{4})年\\s?(\\d{1,2})月\\s?(\\d{1,2})日")
    private val YEAR_MONTH = Regex("(\\d{4})年\\s?(\\d{1,2})月")
    private val SEGMENT_SPLIT = Regex("(\\n| · |：|｜)")
    /** 连续的中文片段（可夹空格、数字）。英文资源里填进中文参数时（如「手机共享存储: photos 0」），按片段再查一次。 */
    private val HAN_RUN = Regex("[\\u3400-\\u9fff\\u3000-\\u303f\\uff00-\\uffef]+(?:[ 0-9A-Za-z./-]*[\\u3400-\\u9fff\\u3000-\\u303f\\uff00-\\uffef]+)*")
    /** 夹在句中的固定标记（配文、记录里常见），整句匹配不到时也要换成英文。 */
    private val MARKERS = listOf(
        Regex("（补）") to " (resent)",
        Regex("（分卷 (\\d+)/(\\d+)）") to " (part $1/$2)",
        Regex("（历史补传）") to " (backfill)"
    )

    @Volatile private var appContext: Context? = null
    @Volatile private var exact: Map<String, String> = emptyMap()
    @Volatile private var templates: List<Entry> = emptyList()
    @Volatile private var loaded = false
    @Volatile private var chinese: Boolean? = null
    private val cache = object : LinkedHashMap<String, String>(256, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > 600
    }

    fun init(context: Context) {
        appContext = context.applicationContext ?: context
    }

    /** 语言切换后清空判断结果和缓存。 */
    fun reset() {
        chinese = null
        synchronized(cache) { cache.clear() }
    }

    /** 显示用：界面不是中文时翻译；没有中文或不需要翻译时原样返回。 */
    fun display(text: CharSequence?): CharSequence? {
        if (text == null || text.isEmpty() || !HAN.containsMatchIn(text)) return text
        val context = appContext ?: return text
        if (showsChinese(context)) return text
        val plain = text.toString()
        val translated = translate(plain)
        // 带样式的文字翻译后不再保留样式，宁可失去加粗也不显示中英混杂。
        return if (translated == plain) text else translated
    }

    fun display(text: String): String = display(text as CharSequence)?.toString() ?: text

    /** 发往 Telegram 的配文和分隔线：跟随界面语言。尚未初始化（例如纯单元测试）时保持中文。 */
    fun outgoing(text: String): String {
        val context = appContext ?: return text
        return if (!HAN.containsMatchIn(text) || showsChinese(context)) text else translate(text)
    }

    /** 当前界面是否中文；尚未初始化时按中文处理（保持原有行为）。 */
    fun prefersChinese(): Boolean = appContext?.let { showsChinese(it) } ?: true

    /**
     * Android 13 起由系统切换语言，新语言在 [reset] 之后才生效。这段空档里若缓存结果，切到中文后仍会一直翻译成英文，
     * 所以每次直接读系统配置，开销很小。更早的版本读取保存的选择，切换前已写好，可以缓存。
     */
    private fun showsChinese(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) AppLanguage.showsChinese(context)
        else chinese ?: AppLanguage.showsChinese(context).also { chinese = it }

    /** 供测试直接调用：不看当前语言，强制翻译成英文。 */
    internal fun translate(text: String): String {
        if (!HAN.containsMatchIn(text)) return text
        synchronized(cache) { cache[text]?.let { return it } }
        ensureLoaded()
        val translated = translateNoCache(text, 0)
        // 整句和分段都对不上时，最后把仍是中文的片段逐个查表，查不到的保留原文。
        val leftovers = if (HAN.containsMatchIn(translated)) {
            HAN_RUN.replace(translated) { match -> whole(match.value, 1) ?: match.value }
        } else translated
        val result = translateDates(leftovers)
        synchronized(cache) { cache[text] = result }
        return result
    }

    private fun translateNoCache(text: String, depth: Int): String {
        if (!HAN.containsMatchIn(text) || depth > 4) return text
        whole(text, depth)?.let { return it }
        // 按换行、「 · 」、冒号等分段，各段分别翻译后按原分隔符拼回。
        val parts = SEGMENT_SPLIT.split(text)
        if (parts.size > 1) {
            val separators = SEGMENT_SPLIT.findAll(text).map { it.value }.toList()
            val out = StringBuilder()
            parts.forEachIndexed { index, part ->
                out.append(translateSentences(part, depth))
                if (index < separators.size) out.append(englishSeparator(separators[index]))
            }
            return out.toString()
        }
        return translateSentences(text, depth)
    }

    private fun englishSeparator(separator: String) = when (separator) {
        "：" -> ": "
        "｜" -> " | "
        else -> separator
    }

    /** 一段里有多句时逐句翻译；整段已能对上就直接用。 */
    private fun translateSentences(segment: String, depth: Int): String {
        if (!HAN.containsMatchIn(segment)) return segment
        whole(segment, depth)?.let { return it }
        val sentences = Regex("(?<=[。；！？])").split(segment).filter { it.isNotEmpty() }
        if (sentences.size <= 1) return segment
        return sentences.joinToString(" ") { sentence ->
            val trimmed = sentence.trim()
            whole(trimmed, depth) ?: whole(trimmed.trimEnd('。', '；'), depth) ?: trimmed
        }.replace("。 ", ". ").let { if (it.endsWith("。")) it.dropLast(1) + "." else it }
    }

    /** 整句匹配：先查无变量的整句，再按模板匹配，最后去掉开头的 [错误代码] 再试。 */
    private fun whole(text: String, depth: Int): String? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        exact[trimmed]?.let { return keepPadding(text, trimmed, it) }
        for (entry in templates) {
            val matcher = entry.pattern.matcher(trimmed)
            if (!matcher.matches()) continue
            var output = entry.english
            for (group in 1..matcher.groupCount()) {
                val value = matcher.group(group).orEmpty()
                output = output.replace("{${group - 1}}", translateNoCache(value, depth + 1))
            }
            return keepPadding(text, trimmed, output)
        }
        CODE_PREFIX.matchEntire(trimmed)?.let { match ->
            val rest = match.groupValues[2]
            if (HAN.containsMatchIn(rest)) {
                val translated = whole(rest, depth + 1) ?: return null
                return keepPadding(text, trimmed, match.groupValues[1] + translated)
            }
        }
        return null
    }

    private fun keepPadding(original: String, trimmed: String, translated: String): String {
        val start = original.indexOf(trimmed)
        return original.substring(0, start) + translated + original.substring(start + trimmed.length)
    }

    private fun translateDates(text: String): String {
        val marked = MARKERS.fold(text) { current, (pattern, english) -> pattern.replace(current, english) }
        val withDays = FULL_DATE.replace(marked) { m ->
            "${monthName(m.groupValues[2])} ${m.groupValues[3].toInt()}, ${m.groupValues[1]}"
        }
        return YEAR_MONTH.replace(withDays) { m -> "${monthName(m.groupValues[2])} ${m.groupValues[1]}" }
    }

    private fun monthName(month: String): String =
        month.toIntOrNull()?.takeIf { it in 1..12 }?.let { Month.of(it).getDisplayName(TextStyle.SHORT, Locale.ENGLISH) } ?: month

    private fun ensureLoaded() {
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val context = appContext
            val exactMap = HashMap<String, String>()
            val list = ArrayList<Entry>()
            if (context != null) {
                runCatching {
                    context.assets.open("i18n/runtime_en.tsv").bufferedReader(Charsets.UTF_8).useLines { lines ->
                        lines.filter { it.isNotBlank() && !it.startsWith("#") }.forEach { line ->
                            val tab = line.indexOf('\t')
                            if (tab <= 0) return@forEach
                            val chineseText = line.substring(0, tab)
                            val english = line.substring(tab + 1).replace("\\n", "\n")
                            val source = chineseText.replace("\\n", "\n")
                            if (!PLACEHOLDER.containsMatchIn(source)) {
                                exactMap[source] = english
                            } else {
                                list += Entry(compile(source), english, PLACEHOLDER.replace(source, "").length)
                            }
                        }
                    }
                }
            }
            exact = exactMap
            templates = list.sortedByDescending { it.weight }
            loaded = true
        }
    }

    private fun compile(source: String): Pattern {
        val regex = StringBuilder()
        var last = 0
        PLACEHOLDER.findAll(source).forEach { match ->
            if (match.range.first > last) regex.append(Pattern.quote(source.substring(last, match.range.first)))
            regex.append("(.+?)")
            last = match.range.last + 1
        }
        if (last < source.length) regex.append(Pattern.quote(source.substring(last)))
        return Pattern.compile(regex.toString(), Pattern.DOTALL)
    }
}
