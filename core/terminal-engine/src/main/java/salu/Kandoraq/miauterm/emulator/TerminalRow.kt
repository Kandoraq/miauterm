package salu.Kandoraq.miauterm.emulator

class TerminalRow(val cols: Int) {
    companion object {

        const val WIDE_TAIL = '\u0000'

        const val ASTRAL = '\uFFFF'
    }

    val chars = CharArray(cols) { ' ' }
    val fgColors = IntArray(cols) { TerminalColor.DEFAULT_FG }
    val bgColors = IntArray(cols) { TerminalColor.DEFAULT_BG }
    val styles = ByteArray(cols) { 0 }
    val isSearchMatch = BooleanArray(cols) { false }
    val isSearchCurrent = BooleanArray(cols) { false }
    val isUrlLink = BooleanArray(cols) { false }
    var isWrapped: Boolean = false

    var hasWide: Boolean = false
        private set

    fun isTail(col: Int): Boolean {
        if (col <= 0 || col >= cols) return false
        val ch = chars[col]
        return if (ch == WIDE_TAIL) {
            isWideHead(col - 1)
        } else {
            Character.isLowSurrogate(ch) && Character.isHighSurrogate(chars[col - 1])
        }
    }

    fun isWideHead(col: Int): Boolean {
        if (col < 0 || col + 1 >= cols) return false
        val ch = chars[col]
        val next = chars[col + 1]
        return if (next == WIDE_TAIL) {
            ch.code >= CharWidth.FIRST_NOT_NARROW && !Character.isSurrogate(ch) && CharWidth.of(ch) == 2
        } else {
            Character.isHighSurrogate(ch) && Character.isLowSurrogate(next)
        }
    }

    private fun breakWideAround(from: Int, to: Int) {
        if (from > 0 && isTail(from)) blankCell(from - 1)
        if (to < cols && isTail(to)) blankCell(to)
    }

    private fun blankCell(i: Int) {
        val wasWide = chars[i] == WIDE_TAIL || chars[i] == ASTRAL || Character.isSurrogate(chars[i]) ||
            (chars[i].code >= CharWidth.FIRST_NOT_NARROW && CharWidth.of(chars[i]) == 2)
        chars[i] = ' '
        fgColors[i] = TerminalColor.DEFAULT_FG
        bgColors[i] = TerminalColor.DEFAULT_BG
        styles[i] = 0
        isSearchMatch[i] = false
        isSearchCurrent[i] = false
        isUrlLink[i] = false
        setLink(i, null)
        clearCombining(i)
        refreshHasCombining()
        astral?.let { if (i in it.indices) it[i] = 0 }
        if (hasWide && wasWide) hasWide = containsWide()
    }

    private fun containsWide(): Boolean {
        for (i in 0 until cols) {
            val ch = chars[i]
            if (ch == WIDE_TAIL || ch == ASTRAL || Character.isSurrogate(ch) ||
                (ch.code >= CharWidth.FIRST_NOT_NARROW && CharWidth.of(ch) == 2)
            ) {
                return true
            }
        }
        return false
    }

    private fun removeBrokenWide() {
        var i = 0
        while (i < cols) {
            val ch = chars[i]
            if (isWideHead(i)) {
                i += 2
                continue
            }
            if (ch == WIDE_TAIL || Character.isSurrogate(ch) ||
                (ch.code >= CharWidth.FIRST_NOT_NARROW && CharWidth.of(ch) == 2)
            ) {
                blankCell(i)
            }
            i++
        }
    }

    var links: Array<String?>? = null
        private set

    fun linkAt(col: Int): String? {
        val l = links ?: return null
        return if (col in l.indices) l[col] else null
    }

    fun hasLinkAt(col: Int): Boolean = linkAt(col) != null

    private fun setLink(col: Int, link: String?) {
        var l = links
        if (l == null) {
            if (link == null) return
            l = arrayOfNulls(cols)
            links = l
        }
        if (col in l.indices) l[col] = link
    }

    private var combining: Array<String?>? = null

    var hasCombining: Boolean = false
        private set

    fun combiningAt(col: Int): String? {
        val c = combining ?: return null
        return if (col in c.indices) c[col] else null
    }

    fun appendCombining(col: Int, codePoint: Int) {
        if (col !in 0 until cols) return
        val head = if (isTail(col)) col - 1 else col
        if (head !in 0 until cols) return
        var c = combining
        if (c == null) {
            c = arrayOfNulls(cols)
            combining = c
        }
        val text = String(Character.toChars(codePoint))
        c[head] = (c[head] ?: "") + text
        hasCombining = true
    }

    private fun clearCombining(col: Int) {
        val c = combining ?: return
        if (col in c.indices) c[col] = null
    }

    private fun refreshHasCombining() {
        val c = combining ?: run { hasCombining = false; return }
        hasCombining = c.any { it != null }
    }

    private var astral: IntArray? = null

    fun astralAt(col: Int): Int {
        val a = astral
        val cp = if (a != null && col in a.indices) a[col] else 0
        return if (cp in 0x10000..0x10FFFF) cp else 0xFFFD
    }

    fun setAstral(col: Int, cp: Int, fg: Int, bg: Int, style: Byte = 0, link: String? = null) {
        if (col !in 0 until cols) return
        setChar(col, ASTRAL, fg, bg, style, link)
        hasWide = true
        var a = astral
        if (a == null) {
            a = IntArray(cols)
            astral = a
        }
        a[col] = cp
    }

    fun remapColors(remap: TerminalColor.Remap) {
        if (cols == 0) return

        var lastFrom = fgColors[0]
        var lastTo = remap.mapFg(lastFrom)
        for (i in fgColors.indices) {
            val c = fgColors[i]
            if (c != lastFrom) {
                lastFrom = c
                lastTo = remap.mapFg(c)
            }
            fgColors[i] = lastTo
        }
        lastFrom = bgColors[0]
        lastTo = remap.mapBg(lastFrom)
        for (i in bgColors.indices) {
            val c = bgColors[i]
            if (c != lastFrom) {
                lastFrom = c
                lastTo = remap.mapBg(c)
            }
            bgColors[i] = lastTo
        }
    }

    fun clear(fg: Int = TerminalColor.DEFAULT_FG, bg: Int = TerminalColor.DEFAULT_BG) {

        chars.fill(' ')
        fgColors.fill(fg)
        bgColors.fill(bg)
        styles.fill(0)
        isSearchMatch.fill(false)
        isSearchCurrent.fill(false)
        isUrlLink.fill(false)
        hasUrlFlags = false
        links = null
        combining = null
        hasCombining = false
        astral = null
        isWrapped = false
        hasWide = false
    }

    fun setChar(col: Int, char: Char, fg: Int, bg: Int, style: Byte = 0, link: String? = null) {
        if (col in 0 until cols) {
            if (hasWide) breakWideAround(col, col + 1)
            if (char == WIDE_TAIL || Character.isSurrogate(char) ||
                (char.code >= CharWidth.FIRST_NOT_NARROW && CharWidth.of(char) == 2)
            ) hasWide = true
            chars[col] = char
            fgColors[col] = fg
            bgColors[col] = bg
            styles[col] = style
            isSearchMatch[col] = false
            isSearchCurrent[col] = false
            isUrlLink[col] = false
            setLink(col, link)
            clearCombining(col)
        }
        refreshHasCombining()
    }

    fun setWide(col: Int, head: Char, tail: Char, fg: Int, bg: Int, style: Byte, link: String?) {
        if (col < 0 || col + 1 >= cols) return
        if (hasWide) breakWideAround(col, col + 2)
        hasWide = true
        chars[col] = head
        chars[col + 1] = tail
        for (i in col..col + 1) {
            fgColors[i] = fg
            bgColors[i] = bg
            styles[i] = style
            isSearchMatch[i] = false
            isSearchCurrent[i] = false
            isUrlLink[i] = false
            setLink(i, link)
            clearCombining(i)
        }
        refreshHasCombining()
    }

    fun setChars(col: Int, src: CharArray, srcPos: Int, n: Int, fg: Int, bg: Int, style: Byte, link: String?) {
        val from = col.coerceAtLeast(0)
        val to = minOf(col + n, cols)
        if (from >= to) return
        if (hasWide) breakWideAround(from, to)
        System.arraycopy(src, srcPos + (from - col), chars, from, to - from)
        fgColors.fill(fg, from, to)
        bgColors.fill(bg, from, to)
        styles.fill(style, from, to)
        isSearchMatch.fill(false, from, to)
        isSearchCurrent.fill(false, from, to)
        isUrlLink.fill(false, from, to)
        if (link != null || links != null) {
            for (c in from until to) setLink(c, link)
        }
        combining?.let { comb ->
            for (c in from until to) if (c in comb.indices) comb[c] = null
        }
        refreshHasCombining()
    }

    fun clearSearchFlags() {
        for (i in 0 until cols) {
            isSearchMatch[i] = false
            isSearchCurrent[i] = false
        }
    }

    var hasUrlFlags: Boolean = false

    fun clearUrlFlags() {
        if (!hasUrlFlags) return
        isUrlLink.fill(false)
        hasUrlFlags = false
    }

    fun copyFrom(other: TerminalRow) {
        val count = minOf(cols, other.cols)
        System.arraycopy(other.chars, 0, chars, 0, count)
        System.arraycopy(other.fgColors, 0, fgColors, 0, count)
        System.arraycopy(other.bgColors, 0, bgColors, 0, count)
        System.arraycopy(other.styles, 0, styles, 0, count)
        val mCount = minOf(cols, other.isSearchMatch.size)
        System.arraycopy(other.isSearchMatch, 0, isSearchMatch, 0, mCount)
        val cCount = minOf(cols, other.isSearchCurrent.size)
        System.arraycopy(other.isSearchCurrent, 0, isSearchCurrent, 0, cCount)
        val uCount = minOf(cols, other.isUrlLink.size)
        System.arraycopy(other.isUrlLink, 0, isUrlLink, 0, uCount)
        hasUrlFlags = other.hasUrlFlags
        hasWide = other.hasWide
        val otherLinks = other.links
        if (otherLinks == null) {
            links = null
        } else {
            val copy = arrayOfNulls<String>(cols)
            System.arraycopy(otherLinks, 0, copy, 0, minOf(cols, otherLinks.size))
            links = copy
        }
        val otherCombining = other.combining
        if (otherCombining == null) {
            combining = null
            hasCombining = false
        } else {
            val copy = arrayOfNulls<String>(cols)
            System.arraycopy(otherCombining, 0, copy, 0, minOf(cols, otherCombining.size))
            combining = copy
            refreshHasCombining()
        }
        val otherAstral = other.astral
        if (otherAstral == null) {
            astral = null
        } else {
            val copy = IntArray(cols)
            System.arraycopy(otherAstral, 0, copy, 0, minOf(cols, otherAstral.size))
            astral = copy
        }
        isWrapped = other.isWrapped

        if (cols > 0 && other.cols > cols && other.isWideHead(cols - 1)) blankCell(cols - 1)
    }

    fun deleteChars(startCol: Int, count: Int, fg: Int = TerminalColor.DEFAULT_FG, bg: Int = TerminalColor.DEFAULT_BG) {
        if (startCol !in 0 until cols || count <= 0) return
        val clampedCount = minOf(count, cols - startCol)
        val shiftCount = cols - startCol - clampedCount
        if (shiftCount > 0) {
            System.arraycopy(chars, startCol + clampedCount, chars, startCol, shiftCount)
            System.arraycopy(fgColors, startCol + clampedCount, fgColors, startCol, shiftCount)
            System.arraycopy(bgColors, startCol + clampedCount, bgColors, startCol, shiftCount)
            System.arraycopy(styles, startCol + clampedCount, styles, startCol, shiftCount)
            System.arraycopy(isSearchMatch, startCol + clampedCount, isSearchMatch, startCol, shiftCount)
            System.arraycopy(isSearchCurrent, startCol + clampedCount, isSearchCurrent, startCol, shiftCount)
            System.arraycopy(isUrlLink, startCol + clampedCount, isUrlLink, startCol, shiftCount)
            links?.let { System.arraycopy(it, startCol + clampedCount, it, startCol, shiftCount) }
            astral?.let { System.arraycopy(it, startCol + clampedCount, it, startCol, shiftCount) }
            combining?.let { System.arraycopy(it, startCol + clampedCount, it, startCol, shiftCount) }
        }
        val blankStart = cols - clampedCount
        for (i in blankStart until cols) {
            chars[i] = ' '
            fgColors[i] = fg
            bgColors[i] = bg
            styles[i] = 0
            isSearchMatch[i] = false
            isSearchCurrent[i] = false
            isUrlLink[i] = false
            links?.let { l -> if (i in l.indices) l[i] = null }
            astral?.let { a -> if (i in a.indices) a[i] = 0 }
            combining?.let { c -> if (i in c.indices) c[i] = null }
        }
        refreshHasCombining()
        removeBrokenWide()
        hasWide = containsWide()
    }

    fun insertChars(startCol: Int, count: Int, fg: Int = TerminalColor.DEFAULT_FG, bg: Int = TerminalColor.DEFAULT_BG) {
        if (startCol !in 0 until cols || count <= 0) return
        val clampedCount = minOf(count, cols - startCol)
        val shiftCount = cols - startCol - clampedCount
        if (shiftCount > 0) {
            System.arraycopy(chars, startCol, chars, startCol + clampedCount, shiftCount)
            System.arraycopy(fgColors, startCol, fgColors, startCol + clampedCount, shiftCount)
            System.arraycopy(bgColors, startCol, bgColors, startCol + clampedCount, shiftCount)
            System.arraycopy(styles, startCol, styles, startCol + clampedCount, shiftCount)
            System.arraycopy(isSearchMatch, startCol, isSearchMatch, startCol + clampedCount, shiftCount)
            System.arraycopy(isSearchCurrent, startCol, isSearchCurrent, startCol + clampedCount, shiftCount)
            System.arraycopy(isUrlLink, startCol, isUrlLink, startCol + clampedCount, shiftCount)
            links?.let { System.arraycopy(it, startCol, it, startCol + clampedCount, shiftCount) }
            astral?.let { System.arraycopy(it, startCol, it, startCol + clampedCount, shiftCount) }
            combining?.let { System.arraycopy(it, startCol, it, startCol + clampedCount, shiftCount) }
        }
        for (i in startCol until minOf(cols, startCol + clampedCount)) {
            chars[i] = ' '
            fgColors[i] = fg
            bgColors[i] = bg
            styles[i] = 0
            isSearchMatch[i] = false
            isSearchCurrent[i] = false
            isUrlLink[i] = false
            links?.let { l -> if (i in l.indices) l[i] = null }
            astral?.let { a -> if (i in a.indices) a[i] = 0 }
            combining?.let { c -> if (i in c.indices) c[i] = null }
        }
        refreshHasCombining()
        removeBrokenWide()
        hasWide = containsWide()
    }

    fun appendText(sb: StringBuilder, from: Int, to: Int) {
        val start = from.coerceAtLeast(0)
        val end = to.coerceAtMost(cols)
        if (start >= end) return
        if (!hasWide && !hasCombining) {
            sb.append(chars, start, end - start)
            return
        }
        for (i in start until end) {
            val ch = chars[i]
            if (ch == ASTRAL) {
                sb.appendCodePoint(astralAt(i))
                combiningAt(i)?.let { sb.append(it) }
            } else if (ch != WIDE_TAIL) {
                sb.append(ch)
                combiningAt(i)?.let { sb.append(it) }
            }
        }
    }

    fun getText(): String {
        var lastNonSpace = cols - 1
        while (lastNonSpace >= 0 && chars[lastNonSpace] == ' ') {
            lastNonSpace--
        }
        if (lastNonSpace < 0) return ""
        if (!hasWide && !hasCombining) return String(chars, 0, lastNonSpace + 1)
        val sb = StringBuilder(lastNonSpace + 1)
        appendText(sb, 0, lastNonSpace + 1)
        return sb.toString()
    }

    fun textColumns(): IntArray? {
        if (!hasWide && !hasCombining) return null
        var lastNonSpace = cols - 1
        while (lastNonSpace >= 0 && chars[lastNonSpace] == ' ') lastNonSpace--

        val out = IntArray((lastNonSpace + 1) * 4)
        var n = 0
        for (i in 0..lastNonSpace) {
            val ch = chars[i]
            if (ch == WIDE_TAIL) continue
            out[n++] = i
            if (ch == ASTRAL) out[n++] = i
            combiningAt(i)?.let { text ->
                repeat(text.length) {
                    if (n < out.size) out[n++] = i
                }
            }
        }
        return out.copyOf(n)
    }
}
