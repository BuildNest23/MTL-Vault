package com.example.replacement

import com.example.logging.AppLogger
import java.util.regex.Pattern

data class ReplacementRule(
    val find: String,
    val replace: String,
    val caseSensitive: Boolean = false,
    val wholeWord: Boolean = true,
    val isRegex: Boolean = false,
    val compiledPattern: Pattern? = null
)

data class ContentCacheKey(
    val chapterId: String,
    val rulesHash: Int,
    val contentHash: Int
)

object ReplacementEngine {

    private val GROUP_REF = Regex("""\$(?:\d+|\{\w+\})""")

    const val MAX_RULES = 500
    const val MAX_PATTERN_LENGTH = 200
    const val LARGE_TEXT_THRESHOLD = 500_000
    private const val CHUNK_SIZE = 250_000

    private val KNOWN_FLAGS = setOf(
        "cs", "case", "casesensitive",
        "nww", "any", "sub", "substring", "partial",
        "ww", "whole", "wholeword",
        "re", "regex"
    )
    private val FLAG_SPLIT_REGEX = Regex("[\\s,]+")
    private val EXCESSIVE_NEWLINES_REGEX = Regex("\n{3,}")
    private val ZERO_WIDTH_REGEX = Regex("[\u200B-\u200D\uFEFF]")

    // In-memory LRU cache for parsed rules
    private val parsedRulesCache = object : LinkedHashMap<String, List<ReplacementRule>>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<ReplacementRule>>?): Boolean {
            return size > 30
        }
    }

    // In-memory LRU cache for processed chapter content
    private val contentCache = object : LinkedHashMap<ContentCacheKey, String>(50, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ContentCacheKey, String>?): Boolean {
            return size > 50
        }
    }

    @Synchronized
    fun getCachedRenderedContent(chapterId: String, rulesHash: Int, contentHash: Int): String? {
        return contentCache[ContentCacheKey(chapterId, rulesHash, contentHash)]
    }

    @Synchronized
    fun cacheRenderedContent(chapterId: String, rulesHash: Int, contentHash: Int, content: String) {
        contentCache[ContentCacheKey(chapterId, rulesHash, contentHash)] = content
    }

    @Synchronized
    fun invalidateCache() {
        contentCache.clear()
        parsedRulesCache.clear()
        AppLogger.i("ReplacementEngine", "Replacement cache invalidated")
    }

    @Synchronized
    fun invalidateChapter(chapterId: String) {
        contentCache.keys.removeAll { it.chapterId == chapterId }
    }

    private class GroupTracker(
        var hasQuantifier: Boolean = false,
        var hasAlternation: Boolean = false,
        var hasBackref: Boolean = false
    )

    /**
     * Checks whether a regex pattern is free of common ReDoS (catastrophic backtracking) hazards:
     * - Nested quantifiers across arbitrary group depth, e.g. `(a+)+`, `((a+))+`, `(.*a){2,}`
     * - Quantified alternations, e.g. `(a|a)+`, `(a|b+)*`
     * - Repeated backreferences, e.g. `(.+)\1+` or backreference inside a quantified group
     * - Consecutive unescaped quantifiers (preserving escaped literal quantifiers like `\*+`, `\++`)
     */
    fun isSafeRegex(pattern: String): Boolean {
        if (pattern.isBlank()) return false

        val stack = ArrayDeque<GroupTracker>()
        val len = pattern.length
        var i = 0
        var inCharClass = false
        var lastTokenWasQuantifier = false
        var lastTokenWasBackref = false

        fun parseBraceQuantifier(startIdx: Int): Pair<Int, Boolean>? {
            // Parses {m}, {m,}, or {m,n}. Returns (endIdxExclusive, canRepeatMoreThanOnce) or null.
            if (startIdx >= len || pattern[startIdx] != '{') return null
            var j = startIdx + 1
            val mStart = j
            while (j < len && pattern[j] in '0'..'9') j++
            if (j == mStart || j >= len) return null
            val m = pattern.substring(mStart, j).toIntOrNull() ?: return null
            return when (pattern[j]) {
                '}' -> Pair(j + 1, m > 1)
                ',' -> {
                    j++
                    val nStart = j
                    while (j < len && pattern[j] in '0'..'9') j++
                    if (j >= len || pattern[j] != '}') return null
                    val unboundedOrMulti = if (j == nStart) true else (pattern.substring(nStart, j).toIntOrNull() ?: 2) > 1
                    Pair(j + 1, unboundedOrMulti)
                }
                else -> null
            }
        }

        while (i < len) {
            val c = pattern[i]
            if (c == '\\') {
                if (i + 1 >= len) return false
                val next = pattern[i + 1]
                lastTokenWasQuantifier = false
                if (!inCharClass && next in '1'..'9') {
                    lastTokenWasBackref = true
                    stack.lastOrNull()?.hasBackref = true
                    i += 2
                } else if (!inCharClass && next == 'k' && i + 2 < len && pattern[i + 2] == '<') {
                    val close = pattern.indexOf('>', i + 3)
                    if (close == -1) return false
                    lastTokenWasBackref = true
                    stack.lastOrNull()?.hasBackref = true
                    i = close + 1
                } else {
                    // Escaped literal such as \* or \+ — NOT a quantifier
                    lastTokenWasBackref = false
                    i += 2
                }
                continue
            }

            if (inCharClass) {
                if (c == ']') inCharClass = false
                i++
                continue
            }

            when (c) {
                '[' -> {
                    inCharClass = true
                    lastTokenWasQuantifier = false
                    lastTokenWasBackref = false
                    // A ']' immediately after '[' or '[^' is literal in Java regex
                    i++
                    if (i < len && pattern[i] == '^') i++
                    if (i < len && pattern[i] == ']') i++
                }
                '(' -> {
                    stack.addLast(GroupTracker())
                    lastTokenWasQuantifier = false
                    lastTokenWasBackref = false
                    i++
                }
                ')' -> {
                    val closed = if (stack.isNotEmpty()) stack.removeLast() else null
                    i++
                    // Check if a repeating quantifier immediately follows this group
                    var k = i
                    while (k < len && pattern[k].isWhitespace()) k++
                    val groupQuantifier = when {
                        k < len && (pattern[k] == '+' || pattern[k] == '*') -> Pair(k + 1, true)
                        k < len && pattern[k] == '{' -> parseBraceQuantifier(k)
                        else -> null
                    }
                    if (groupQuantifier != null && closed != null) {
                        val (_, canRepeat) = groupQuantifier
                        if (canRepeat && (closed.hasQuantifier || closed.hasAlternation || closed.hasBackref)) {
                            return false
                        }
                    }
                    if (closed != null) {
                        val parent = stack.lastOrNull()
                        if (parent != null) {
                            if (closed.hasQuantifier || groupQuantifier != null) parent.hasQuantifier = true
                            if (closed.hasBackref) parent.hasBackref = true
                        }
                    }
                    if (groupQuantifier != null) {
                        i = groupQuantifier.first
                        lastTokenWasQuantifier = true
                    } else {
                        lastTokenWasQuantifier = false
                    }
                    lastTokenWasBackref = false
                }
                '|' -> {
                    stack.lastOrNull()?.hasAlternation = true
                    lastTokenWasQuantifier = false
                    lastTokenWasBackref = false
                    i++
                }
                '+', '*' -> {
                    if (lastTokenWasQuantifier) {
                        if (c == '+') {
                            // Single possessive modifier (e.g. a++, a*+, a{1,5}+) prevents backtracking
                            lastTokenWasQuantifier = false
                            lastTokenWasBackref = false
                            i++
                            continue
                        }
                        return false
                    }
                    if (lastTokenWasBackref) return false
                    stack.lastOrNull()?.hasQuantifier = true
                    lastTokenWasQuantifier = true
                    lastTokenWasBackref = false
                    i++
                }
                '?' -> {
                    // Lazy modifier after + / * / {...} (e.g. .*?, .+?) is safe; standalone ? is non-repeating
                    lastTokenWasQuantifier = false
                    lastTokenWasBackref = false
                    i++
                }
                '{' -> {
                    val parsed = parseBraceQuantifier(i)
                    if (parsed != null) {
                        val (endIdx, canRepeat) = parsed
                        if (lastTokenWasQuantifier) return false
                        if (lastTokenWasBackref && canRepeat) return false
                        if (canRepeat) stack.lastOrNull()?.hasQuantifier = true
                        lastTokenWasQuantifier = true
                        lastTokenWasBackref = false
                        i = endIdx
                    } else {
                        lastTokenWasQuantifier = false
                        lastTokenWasBackref = false
                        i++
                    }
                }
                else -> {
                    if (!c.isWhitespace()) {
                        lastTokenWasQuantifier = false
                        lastTokenWasBackref = false
                    }
                    i++
                }
            }
        }

        return try {
            Pattern.compile(pattern)
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Normalizes text before rendering:
     * 1. Converts \r\n and \r to \n
     * 2. Collapses 3+ consecutive newlines to 2 (\n\n)
     * 3. Strips zero-width characters (U+200B..U+200D, U+FEFF)
     * 4. Replaces non-breaking space (U+00A0) with standard space
     */
    fun normalizeText(text: String): String {
        if (text.isEmpty()) return text
        // 1. Convert \r\n and \r to \n
        var s = text.replace("\r\n", "\n").replace('\r', '\n')
        // 2. Collapse 3+ consecutive newlines to 2 (\n\n)
        s = s.replace(EXCESSIVE_NEWLINES_REGEX, "\n\n")
        // 3. Strip zero-width characters (U+200B..U+200D, U+FEFF)
        s = s.replace(ZERO_WIDTH_REGEX, "")
        // 4. Replace non-breaking space (U+00A0) with standard space
        s = s.replace('\u00A0', ' ')
        return s
    }

    @Synchronized
    fun parseRules(text: String?): List<ReplacementRule> {
        if (text.isNullOrBlank()) return emptyList()

        // Check LRU rules cache
        val cached = parsedRulesCache[text]
        if (cached != null) {
            return cached
        }

        val rules = mutableListOf<ReplacementRule>()
        val lines = text.lines()

        for (raw in lines) {
            if (rules.size >= MAX_RULES) {
                AppLogger.w("ReplacementEngine", "Rule limit reached (max $MAX_RULES). Skipping further rules.")
                break
            }

            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue

            var cs = false
            var ww = true
            var isRegex = false
            var rest = line

            // Only consume a leading [...] block when every token inside is a recognized flag
            // so LitRPG tags like `[System] => System` and regex classes like `[re] [0-9]+ => NUM` remain intact.
            while (rest.startsWith("[")) {
                val closeIdx = rest.indexOf(']')
                if (closeIdx > 1) {
                    val flagStr = rest.substring(1, closeIdx).lowercase()
                    val flags = flagStr.split(FLAG_SPLIT_REGEX).filter { it.isNotBlank() }
                    if (flags.isNotEmpty() && flags.all { it in KNOWN_FLAGS }) {
                        for (f in flags) {
                            when (f) {
                                "cs", "case", "casesensitive" -> cs = true
                                "nww", "any", "sub", "substring", "partial" -> ww = false
                                "ww", "whole", "wholeword" -> ww = true
                                "re", "regex" -> isRegex = true
                            }
                        }
                        rest = rest.substring(closeIdx + 1).trim()
                    } else {
                        break
                    }
                } else {
                    break
                }
            }

            // Find separator: prefer "=>" and "->" over "=" so patterns containing "=" (e.g. "A = B => C") split cleanly
            var sepIdx = -1
            var sepLen = 0
            for (sep in listOf("=>", "->")) {
                val idx = rest.indexOf(sep)
                if (idx >= 0 && (sepIdx == -1 || idx < sepIdx)) {
                    sepIdx = idx
                    sepLen = sep.length
                }
            }
            if (sepIdx < 0) {
                if (isRegex) {
                    // Regex rules may contain "=" inside lookarounds such as (?=...) or (?<=...)
                    var k = 0
                    while (k < rest.length) {
                        if (rest[k] == '=') {
                            val isLookaround = (k >= 2 && rest.regionMatches(k - 2, "(?", 0, 2)) ||
                                (k >= 3 && rest.regionMatches(k - 3, "(?<", 0, 3))
                            if (!isLookaround) { sepIdx = k; sepLen = 1; break }
                        }
                        k++
                    }
                } else {
                    val idx = rest.indexOf('=')
                    if (idx >= 0) {
                        sepIdx = idx
                        sepLen = 1
                    }
                }
            }

            if (sepIdx < 0) continue

            val find = rest.substring(0, sepIdx).trim()
            val replace = rest.substring(sepIdx + sepLen).trim()

            if (find.isEmpty()) {
                AppLogger.w("ReplacementEngine", "Skipping empty find pattern in line: '$line'")
                continue
            }

            if (find.length > MAX_PATTERN_LENGTH) {
                AppLogger.w("ReplacementEngine", "Pattern exceeds max length ($MAX_PATTERN_LENGTH chars): '${find.take(30)}...'. Skipping.")
                continue
            }

            if (isRegex) {
                if (!isSafeRegex(find)) {
                    AppLogger.w("ReplacementEngine", "Unsafe regex pattern detected (catastrophic backtracking risk): '$find'. Falling back to literal match.")
                    isRegex = false
                }
            }

            // Pre-compile Pattern instance for performance
            val flags = if (cs) 0 else Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
            val compiled = try {
                if (isRegex) {
                    Pattern.compile(find, flags)
                } else {
                    Pattern.compile(Pattern.quote(find), flags)
                }
            } catch (e: Exception) {
                AppLogger.w("ReplacementEngine", "Failed to compile pattern for '$find': ${e.message}")
                null
            }

            rules.add(ReplacementRule(find, replace, cs, ww, isRegex, compiled))
        }

        parsedRulesCache[text] = rules
        return rules
    }

    fun applyRules(text: String, rules: List<ReplacementRule>): String {
        if (rules.isEmpty() || text.isEmpty()) return text

        // If text exceeds 500k chars, use chunked approach to avoid OOM
        if (text.length > LARGE_TEXT_THRESHOLD) {
            return applyRulesChunked(text, rules)
        }

        var result = text
        for (rule in rules) {
            result = applySingleRule(result, rule)
        }
        return result
    }

    private fun applyRulesChunked(text: String, rules: List<ReplacementRule>): String {
        AppLogger.i("ReplacementEngine", "Applying rules on large text (${text.length} chars) using chunked processing")
        val chunks = mutableListOf<String>()
        var start = 0
        while (start < text.length) {
            if (start + CHUNK_SIZE >= text.length) {
                chunks.add(text.substring(start))
                break
            }
            var end = start + CHUNK_SIZE
            val nextNewline = text.indexOf('\n', end)
            if (nextNewline != -1 && nextNewline - start < CHUNK_SIZE + 50_000) {
                end = nextNewline + 1
            }
            chunks.add(text.substring(start, end))
            start = end
        }

        val sb = StringBuilder(text.length)
        for (chunk in chunks) {
            var chunkResult = chunk
            for (rule in rules) {
                chunkResult = applySingleRule(chunkResult, rule)
            }
            sb.append(chunkResult)
        }
        return sb.toString()
    }

    private fun applySingleRule(text: String, rule: ReplacementRule): String {
        if (rule.find.isEmpty()) return text
        return try {
            val pattern = rule.compiledPattern ?: run {
                val flags = if (rule.caseSensitive) 0 else Pattern.CASE_INSENSITIVE or Pattern.UNICODE_CASE
                if (rule.isRegex) {
                    Pattern.compile(rule.find, flags)
                } else {
                    Pattern.compile(Pattern.quote(rule.find), flags)
                }
            }

            val matcher = pattern.matcher(text)
            val sb = StringBuffer()
            // Regex rules may use $1..$N capture-group references in the replacement if valid for this pattern
            val useGroupRefs = rule.isRegex && GROUP_REF.containsMatchIn(rule.replace) &&
                isValidReplacement(rule.replace, matcher.groupCount(), namedGroups(pattern.pattern()))

            while (matcher.find()) {
                val start = matcher.start()
                val end = matcher.end()

                var shouldReplace = true
                if (!rule.isRegex && rule.wholeWord) {
                    if (start > 0) {
                        val prevChar = text[start - 1]
                        if (isWordChar(prevChar)) {
                            shouldReplace = false
                        }
                    }
                    if (shouldReplace && end < text.length) {
                        val nextChar = text[end]
                        if (isWordChar(nextChar)) {
                            shouldReplace = false
                        }
                    }
                }

                if (shouldReplace) {
                    if (useGroupRefs) {
                        matcher.appendReplacement(sb, rule.replace)
                    } else {
                        matcher.appendReplacement(sb, MatcherUtils.quoteReplacement(rule.replace))
                    }
                } else {
                    matcher.appendReplacement(sb, MatcherUtils.quoteReplacement(matcher.group()))
                }
            }
            matcher.appendTail(sb)
            sb.toString()
        } catch (e: Exception) {
            AppLogger.e("ReplacementEngine", "Error applying rule: ${rule.find}", e)
            text
        }
    }

    private val NAMED_GROUP = Regex("""\(\?<([a-zA-Z][a-zA-Z0-9]*)>""")

    private fun namedGroups(pattern: String): Set<String> =
        NAMED_GROUP.findAll(pattern).map { it.groupValues[1] }.toSet()

    /**
     * Mirrors java.util.regex.Matcher.appendReplacement rules so an invalid reference
     * falls back to literal text instead of throwing:
     *  - "\x" escapes the next char
     *  - "$n": first digit must be <= groupCount; further digits are consumed only while
     *    the resulting number is still <= groupCount (so "$10" with 1 group = "$1" + "0")
     *  - "${name}" must name a group that exists in the pattern
     */
    private fun isValidReplacement(replacement: String, groupCount: Int, names: Set<String>): Boolean {
        var i = 0
        val len = replacement.length
        while (i < len) {
            val c = replacement[i]
            if (c == '\\') {
                i++
                if (i >= len) return false
                i++
            } else if (c == '$') {
                i++
                if (i >= len) return false
                val next = replacement[i]
                if (next == '{') {
                    val close = replacement.indexOf('}', i)
                    if (close == -1) return false
                    val name = replacement.substring(i + 1, close)
                    if (name !in names) return false
                    i = close + 1
                } else if (next in '0'..'9') {
                    var num = next - '0'
                    if (num > groupCount) return false
                    i++
                    while (i < len && replacement[i] in '0'..'9') {
                        val newNum = num * 10 + (replacement[i] - '0')
                        if (newNum > groupCount) break
                        num = newNum
                        i++
                    }
                } else {
                    return false
                }
            } else {
                i++
            }
        }
        return true
    }

    private fun isWordChar(c: Char): Boolean {
        return Character.isLetterOrDigit(c) || c == '_'
    }
}

private object MatcherUtils {
    fun quoteReplacement(s: String): String {
        return java.util.regex.Matcher.quoteReplacement(s)
    }
}
