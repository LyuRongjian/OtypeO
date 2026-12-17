package com.otypeo.ime

import kotlin.math.floor

/** Commands returned by [RingController] and executed against the InputConnection. */
sealed interface Command {
    data class Commit(val text: String) : Command
    data object DeleteBackward : Command
    data object Enter : Command
    data object Hide : Command
}

enum class Page { LETTERS, SYMBOLS, DIGITS, MENU }

enum class RingAction {
    LETTER,
    SHIFT,
    OPEN_SYMBOLS,
    OPEN_DIGITS,
    OPEN_MENU,
    COMMIT_TEXT,
    BACKSPACE,
    SPACE,
    ENTER,
    BACK_TO_LETTERS,
    TOGGLE_CHINESE,
    SENS_DOWN,
    SENS_UP,
    TOGGLE_VIBRATE,
    PREVIEW_LESS,
    PREVIEW_MORE,
    TOGGLE_LARGE_TEXT,
    HIDE,
    NEXT_SYMBOLS,
    NEXT_DIGITS,
}

data class RingItem(
    val label: String,
    val action: RingAction,
    val value: String = "",
    val functionKey: Boolean = false,
)

object RingMath {
    /** Spread angles (degrees from the selected slot) of the two visible neighbours on each side. */
    const val WINDOW_SPREAD_1 = 21f
    const val WINDOW_SPREAD_2 = 41f

    /**
     * Visual angular offset (degrees, clockwise positive) of the slot [u] steps
     * clockwise from the selected slot on a dial of [n] slots.
     *
     * The selected slot and its two neighbours on each side are spread out
     * (0°, ±21°, ±41°) so big bubbles have room; all remaining hidden slots
     * are evenly packed as readable labels on the rest of the circle. Returning
     * offsets are strictly increasing for u = 0..n-1.
     */
    fun windowOffsetDeg(u: Int, n: Int): Float {
        if (n <= 0) return 0f
        val uu = ((u % n) + n) % n
        return when (uu) {
            0 -> 0f
            1 -> WINDOW_SPREAD_1
            2 -> WINDOW_SPREAD_2
            n - 1 -> -WINDOW_SPREAD_1
            n - 2 -> -WINDOW_SPREAD_2
            else -> {
                val hidden = n - 5
                if (hidden <= 0) {
                    -WINDOW_SPREAD_2
                } else {
                    val step = (360f - 2f * WINDOW_SPREAD_2) / hidden
                    WINDOW_SPREAD_2 + (uu - 3 + 0.5f) * step
                }
            }
        }
    }

    private fun norm360(v: Float): Float = ((v % 360f) + 360f) % 360f

    private fun inCircularSpan(x: Float, lo: Float, hi: Float): Boolean {
        val l = norm360(lo)
        val h = norm360(hi)
        val v = norm360(x)
        return if (l <= h) v in l..h else (v >= l || v <= h)
    }

    /**
     * Inverse of [windowOffsetDeg] relative to the currently selected slot:
     * maps an absolute stick/finger angle to the slot drawn in that direction
     * on the spread dial. [marginRatio] widens the current slot slightly so
     * small jitter around a boundary does not flip the selection.
     */
    fun slotForVisualAngle(angleDeg: Float, n: Int, current: Int, marginRatio: Float): Int {
        if (n <= 0) return 0
        val cur = floorModIndex(current, n)
        val stepDeg = 360f / n
        val base = -90f + cur * stepDeg
        val delta = norm360(angleDeg - base)

        val offs = FloatArray(n) { norm360(windowOffsetDeg(it, n)) }
        var raw = -1
        for (u in 0 until n) {
            val prev = if (u == 0) offs[n - 1] - 360f else offs[u - 1]
            val next = if (u == n - 1) offs[0] + 360f else offs[u + 1]
            val lo = (prev + offs[u]) / 2f
            val hi = (offs[u] + next) / 2f
            if (inCircularSpan(delta, lo, hi)) {
                raw = u
                break
            }
        }
        if (raw < 0) raw = 0
        if (raw == 0) return cur

        if (marginRatio > 0f) {
            val prevC = if (cur == 0) offs[n - 1] - 360f else offs[cur - 1]
            val nextC = if (cur == n - 1) offs[0] + 360f else offs[cur + 1]
            val loRel = (prevC + offs[cur]) / 2f - offs[cur]
            val hiRel = (offs[cur] + nextC) / 2f - offs[cur]
            var dRel = delta - offs[cur]
            dRel = ((dRel + 180f) % 360f + 360f) % 360f - 180f
            val margin = marginRatio.coerceIn(0f, 0.49f) * stepDeg
            if (dRel >= loRel - margin && dRel <= hiRel + margin) return cur
        }
        return (cur + raw) % n
    }

    /**
     * Maps a stick angle (degrees, 0 = right, 90 = down, i.e. atan2(y, x)) to a
     * slot on a ring whose slot 0 sits at the top and slot indices grow clockwise.
     *
     * [marginRatio] shrinks the "stay on current slot" hysteresis so small stick
     * jitter around a boundary does not flip the selection back and forth.
     */
    fun slotForAngle(angleDeg: Float, count: Int, current: Int, marginRatio: Float): Int {
        if (count <= 0) return 0
        val step = 360f / count
        val rel = ((angleDeg + 90f) % 360f + 360f) % 360f
        val margin = step * marginRatio.coerceIn(0f, 0.49f)
        var q = rel + step / 2f - margin
        if (q < 0f) q += 360f
        val raw = floor(q / step).toInt()
        return ((raw % count) + count) % count
    }

    fun floorModIndex(index: Int, count: Int): Int {
        if (count <= 0) return 0
        return ((index % count) + count) % count
    }

    /**
     * Whether a touch point (px, py) is on a bubble circle centred at (bx, by)
     * with [radius]. Used for "release on a bubble to confirm": lifting the
     * finger anywhere off the bubble cancels the touch instead of selecting.
     */
    fun isOnBubble(px: Float, py: Float, bx: Float, by: Float, radius: Float): Boolean {
        if (radius <= 0f) return false
        val dx = px - bx
        val dy = py - by
        return dx * dx + dy * dy <= radius * radius
    }
}

/**
 * Platform-independent state machine for the two concentric rings.
 *
 * Outer ring  : page items selected by the left stick, confirmed by pressing it.
 * Inner ring  : Chinese candidates while a pinyin buffer is being composed,
 *               selected by the right stick, confirmed by pressing it.
 */
class RingController(
    chinese: Boolean = true,
    sensitivity: Int = 2,
    vibrate: Boolean = true,
    previewOpacity: Float = DEFAULT_PREVIEW_OPACITY,
    largeText: Boolean = false,
) {
    var page: Page = Page.LETTERS
        private set
    var shift: Boolean = false
        private set
    var chineseEnabled: Boolean = chinese
        private set

    /** 1 = firm (larger hysteresis), 2 = normal, 3 = light. */
    var sensitivity: Int = sensitivity.coerceIn(1, 3)
        private set
    var vibrateEnabled: Boolean = vibrate
        private set

    /** Alpha (0.1..0.9) of the translucent current-letter preview bubble in the inner ring. */
    var previewOpacity: Float = previewOpacity.coerceIn(MIN_PREVIEW_OPACITY, MAX_PREVIEW_OPACITY)
        private set

    /** Larger ring + larger labels and preview text for presbyopia-friendly use. */
    var largeText: Boolean = largeText
        private set

    var composing: String = ""
        private set
    /** Candidates on the current inner-ring page (at most [INNER_PAGE_SIZE]). */
    var candidates: List<String> = emptyList()
        private set
    /** Complete list fetched for the current pinyin buffer, across all pages. */
    private var allCandidates: List<String> = emptyList()
    /** Zero-based page of candidates shown on the inner ring. */
    var innerPage: Int = 0
        private set
    var outerIndex: Int = 0
        private set
    var innerIndex: Int = 0
        private set
    /** Current page inside the symbol / digit rings (labels are paged so every bubble stays large). */
    var symbolPage: Int = 0
        private set
    var digitPage: Int = 0
        private set

    /** Number of inner candidate pages (1-based count; 0 when no candidates). */
    val innerPageCount: Int
        get() = if (allCandidates.isEmpty()) 0 else (allCandidates.size + INNER_PAGE_SIZE - 1) / INNER_PAGE_SIZE

    val totalCandidates: Int
        get() = allCandidates.size

    private var engine: ChineseEngine? = null

    val innerVisible: Boolean
        get() = chineseEnabled && page == Page.LETTERS && composing.isNotEmpty() && candidates.isNotEmpty()

    /** True when a pinyin buffer is active even if it currently has no candidates. */
    val isComposing: Boolean
        get() = page == Page.LETTERS && chineseEnabled && composing.isNotEmpty()

    val items: List<RingItem>
        get() = when (page) {
            Page.LETTERS -> letterItems(shift)
            Page.SYMBOLS -> symbolItems(symbolPage)
            Page.DIGITS -> digitItems(digitPage)
            Page.MENU -> menuItems()
        }

    /** Higher sensitivity -> narrower hysteresis margin -> easier to switch slots. */
    val marginRatio: Float
        get() = when (sensitivity) {
            1 -> 0.22f
            2 -> 0.13f
            else -> 0.05f
        }

    fun setEngine(newEngine: ChineseEngine?) {
        engine = newEngine
        if (composing.isNotEmpty()) {
            refreshCandidates()
        }
    }

    fun applySettings(
        chinese: Boolean,
        newSensitivity: Int,
        vibrate: Boolean,
        newPreviewOpacity: Float = previewOpacity,
        newLargeText: Boolean = largeText,
    ) {
        chineseEnabled = chinese
        sensitivity = newSensitivity.coerceIn(1, 3)
        vibrateEnabled = vibrate
        previewOpacity = newPreviewOpacity.coerceIn(MIN_PREVIEW_OPACITY, MAX_PREVIEW_OPACITY)
        largeText = newLargeText
        if (composing.isNotEmpty() && !chineseEnabled) clearComposition()
    }

    fun reset() {
        page = Page.LETTERS
        composing = ""
        allCandidates = emptyList()
        candidates = emptyList()
        innerPage = 0
        outerIndex = 0
        innerIndex = 0
        symbolPage = 0
        digitPage = 0
    }

    // ---------------------------------------------------------------- outer ring

    /** Moves the outer selection by [delta] slots (keyboard / d-pad style). */
    fun rotateOuter(delta: Int): Boolean {
        val n = items.size
        if (n == 0) return false
        val next = RingMath.floorModIndex(outerIndex + delta, n)
        if (next == outerIndex) return false
        outerIndex = next
        return true
    }

    /** Points the left stick at [angleDeg]; returns true when the highlight moved. */
    fun pointOuter(angleDeg: Float): Boolean {
        val n = items.size
        if (n == 0) return false
        val next = if (page == Page.LETTERS && n >= 6) {
            RingMath.slotForVisualAngle(angleDeg, n, outerIndex, marginRatio)
        } else {
            RingMath.slotForAngle(angleDeg, n, outerIndex, marginRatio)
        }
        if (next == outerIndex) return false
        outerIndex = next
        return true
    }

    /** Directly selects an outer slot (used by touch taps). */
    fun selectOuter(index: Int) {
        if (index in items.indices) outerIndex = index
    }

    /** Directly selects an inner candidate (used by touch taps). */
    fun selectInner(index: Int) {
        if (index in candidates.indices) innerIndex = index
    }

    fun pressOuter(): List<Command> {
        val list = items
        if (list.isEmpty()) return emptyList()
        val idx = outerIndex.coerceIn(0, list.lastIndex)
        val item = list[idx]
        val commands = ArrayList<Command>(2)

        when (item.action) {
            RingAction.LETTER -> {
                if (chineseEnabled) {
                    composing += item.value
                    innerIndex = 0
                    refreshCandidates()
                } else {
                    val text = if (shift) item.value.uppercase() else item.value
                    commands.add(Command.Commit(text))
                    if (shift) shift = false
                }
            }

            RingAction.SHIFT -> {
                commitCompositionIfAny(commands)
                shift = !shift
            }

            RingAction.OPEN_SYMBOLS -> {
                commitCompositionIfAny(commands)
                page = Page.SYMBOLS
                symbolPage = 0
                outerIndex = 0
            }

            RingAction.OPEN_DIGITS -> {
                commitCompositionIfAny(commands)
                page = Page.DIGITS
                digitPage = 0
                outerIndex = 0
            }

            RingAction.OPEN_MENU -> {
                commitCompositionIfAny(commands)
                page = Page.MENU
                outerIndex = 0
            }

            RingAction.NEXT_SYMBOLS -> {
                symbolPage = (symbolPage + 1) % SYMBOL_PAGES
                outerIndex = 0
            }

            RingAction.NEXT_DIGITS -> {
                digitPage = (digitPage + 1) % DIGIT_PAGES
                outerIndex = 0
            }

            RingAction.COMMIT_TEXT -> commands.add(Command.Commit(item.value))

            RingAction.BACKSPACE -> backspace(commands)

            RingAction.SPACE -> commands.add(Command.Commit(" "))

            RingAction.ENTER -> commands.add(Command.Enter)

            RingAction.BACK_TO_LETTERS -> {
                page = Page.LETTERS
                outerIndex = 0
            }

            RingAction.TOGGLE_CHINESE -> {
                chineseEnabled = !chineseEnabled
                if (!chineseEnabled) clearComposition()
            }

            RingAction.SENS_DOWN -> sensitivity = (sensitivity - 1).coerceAtLeast(1)

            RingAction.SENS_UP -> sensitivity = (sensitivity + 1).coerceAtMost(3)

            RingAction.TOGGLE_VIBRATE -> vibrateEnabled = !vibrateEnabled

            RingAction.PREVIEW_LESS -> previewOpacity = (previewOpacity - PREVIEW_OPACITY_STEP).coerceAtLeast(MIN_PREVIEW_OPACITY)

            RingAction.PREVIEW_MORE -> previewOpacity = (previewOpacity + PREVIEW_OPACITY_STEP).coerceAtMost(MAX_PREVIEW_OPACITY)

            RingAction.TOGGLE_LARGE_TEXT -> largeText = !largeText

            RingAction.HIDE -> commands.add(Command.Hide)
        }
        return commands
    }

    // ---------------------------------------------------------------- inner ring

    /**
     * Moves the inner candidate selection by [delta]. Walking past either end of
     * the current page rolls over to the neighbouring page, so a single
     * rotating control can reach every candidate.
     */
    fun rotateInner(delta: Int): Boolean {
        if (!innerVisible) return false
        val n = candidates.size
        var next = innerIndex + delta
        if (next !in 0 until n && innerPageCount > 1 && delta != 0) {
            val dir = if (delta > 0) 1 else -1
            val newPage = RingMath.floorModIndex(innerPage + dir, innerPageCount)
            innerPage = newPage
            syncPage()
            innerIndex = if (dir > 0) 0 else candidates.lastIndex
            return true
        }
        next = RingMath.floorModIndex(next, n)
        if (next == innerIndex) return false
        innerIndex = next
        return true
    }

    /**
     * Jumps to the previous ([delta] < 0) or next ([delta] > 0) page of inner
     * candidates, wrapping around. Returns true when the visible page changed.
     */
    fun pageInner(delta: Int): Boolean {
        if (!innerVisible || delta == 0 || innerPageCount <= 1) return false
        val next = RingMath.floorModIndex(innerPage + if (delta > 0) 1 else -1, innerPageCount)
        if (next == innerPage) return false
        innerPage = next
        innerIndex = 0
        syncPage()
        return true
    }

    private fun syncPage() {
        if (allCandidates.isEmpty()) {
            candidates = emptyList()
            return
        }
        val from = (innerPage * INNER_PAGE_SIZE).coerceIn(0, allCandidates.size)
        val to = (from + INNER_PAGE_SIZE).coerceAtMost(allCandidates.size)
        candidates = allCandidates.subList(from, to)
    }

    /** Points the right stick at [angleDeg] while the candidate ring is visible. */
    fun pointInner(angleDeg: Float): Boolean {
        if (!innerVisible) return false
        val next = RingMath.slotForAngle(angleDeg, candidates.size, innerIndex, marginRatio)
        if (next == innerIndex) return false
        innerIndex = next
        return true
    }

    fun pressInner(): List<Command> {
        if (!innerVisible) return emptyList()
        val word = candidates.getOrNull(innerIndex.coerceIn(0, candidates.lastIndex)) ?: return emptyList()
        clearComposition()
        return listOf(Command.Commit(word))
    }

    /** Commits the highlighted (or first) candidate, used by hardware shortcuts. */
    fun commitCurrentCandidate(): List<Command> {
        if (!innerVisible) return emptyList()
        return pressInner()
    }

    // ---------------------------------------------------------------- editing

    /** Backspace: edits the pinyin buffer first, otherwise deletes text. */
    fun backspace(): List<Command> {
        val commands = ArrayList<Command>(1)
        backspace(commands)
        return commands
    }

    private fun backspace(commands: MutableList<Command>) {
        if (page == Page.LETTERS && composing.isNotEmpty()) {
            composing = composing.dropLast(1)
            innerIndex = 0
            refreshCandidates()
        } else {
            commands.add(Command.DeleteBackward)
        }
    }

    private fun commitCompositionIfAny(commands: MutableList<Command>) {
        if (composing.isEmpty()) return
        val text = candidates.firstOrNull() ?: composing
        commands.add(Command.Commit(text))
        clearComposition()
    }

    fun clearComposition() {
        composing = ""
        allCandidates = emptyList()
        candidates = emptyList()
        innerPage = 0
        innerIndex = 0
    }

    private fun refreshCandidates() {
        allCandidates = if (composing.isEmpty() || !chineseEnabled) {
            emptyList()
        } else {
            engine?.query(composing, MAX_CANDIDATES) ?: emptyList()
        }
        innerPage = 0
        syncPage()
        if (candidates.isEmpty()) {
            innerIndex = 0
        } else {
            innerIndex = innerIndex.coerceIn(0, candidates.lastIndex)
        }
    }

    // ---------------------------------------------------------------- pages

    private fun letterItems(upper: Boolean): List<RingItem> {
        val out = ArrayList<RingItem>(30)
        for (c in 'a'..'z') {
            out.add(RingItem(if (upper) c.uppercaseChar().toString() else c.toString(), RingAction.LETTER, c.toString()))
        }
        out.add(RingItem("!#", RingAction.OPEN_SYMBOLS, functionKey = true))
        out.add(RingItem("Aa", RingAction.SHIFT, functionKey = true))
        out.add(RingItem("123", RingAction.OPEN_DIGITS, functionKey = true))
        out.add(RingItem("⚙", RingAction.OPEN_MENU, functionKey = true))
        return out
    }

    private val SYMBOLS = listOf(
        "，", "。", "？", "！", "、", "：", "；", "“", "”", "（", "）", "《", "》",
        "…", "—", "·", "@", "#", "%", "&", "*", "-", "_", "+", "/", "\"",
    )

    private val DIGIT_KEYS = listOf(
        "1", "2", "3", "4", "5", "6", "7", "8", "9", "0",
        ".", "-", "+", "/", ":", "*", "(", ")", "=",
    )

    private fun symbolItems(pageIndex: Int): List<RingItem> {
        val from = pageIndex * SYMBOL_PAGE_SIZE
        val slice = SYMBOLS.subList(from.coerceAtMost(SYMBOLS.size), (from + SYMBOL_PAGE_SIZE).coerceAtMost(SYMBOLS.size))
        val out = ArrayList<RingItem>(slice.size + 5)
        for (s in slice) out.add(RingItem(s, RingAction.COMMIT_TEXT, s))
        out.add(RingItem("⌫", RingAction.BACKSPACE, functionKey = true))
        out.add(RingItem("␣", RingAction.SPACE, functionKey = true))
        out.add(RingItem("⏎", RingAction.ENTER, functionKey = true))
        out.add(RingItem("abc", RingAction.BACK_TO_LETTERS, functionKey = true))
        out.add(RingItem("更多", RingAction.NEXT_SYMBOLS, functionKey = true))
        return out
    }

    private fun digitItems(pageIndex: Int): List<RingItem> {
        val from = pageIndex * DIGIT_PAGE_SIZE
        val slice = DIGIT_KEYS.subList(from.coerceAtMost(DIGIT_KEYS.size), (from + DIGIT_PAGE_SIZE).coerceAtMost(DIGIT_KEYS.size))
        val out = ArrayList<RingItem>(slice.size + 5)
        for (k in slice) out.add(RingItem(k, RingAction.COMMIT_TEXT, k))
        out.add(RingItem("⌫", RingAction.BACKSPACE, functionKey = true))
        out.add(RingItem("␣", RingAction.SPACE, functionKey = true))
        out.add(RingItem("⏎", RingAction.ENTER, functionKey = true))
        out.add(RingItem("abc", RingAction.BACK_TO_LETTERS, functionKey = true))
        out.add(RingItem("更多", RingAction.NEXT_DIGITS, functionKey = true))
        return out
    }

    private fun menuItems(): List<RingItem> {
        return listOf(
            RingItem("中/英", RingAction.TOGGLE_CHINESE, functionKey = true),
            RingItem("灵敏-", RingAction.SENS_DOWN, functionKey = true),
            RingItem("灵敏+", RingAction.SENS_UP, functionKey = true),
            RingItem("变淡", RingAction.PREVIEW_LESS, functionKey = true),
            RingItem("变浓", RingAction.PREVIEW_MORE, functionKey = true),
            RingItem(if (vibrateEnabled) "震动开" else "震动关", RingAction.TOGGLE_VIBRATE, functionKey = true),
            RingItem(if (largeText) "大字开" else "大字关", RingAction.TOGGLE_LARGE_TEXT, functionKey = true),
            RingItem("隐藏", RingAction.HIDE, functionKey = true),
            RingItem("返回", RingAction.BACK_TO_LETTERS, functionKey = true),
        )
    }

    companion object {
        const val DEFAULT_PREVIEW_OPACITY = 0.35f
        const val MIN_PREVIEW_OPACITY = 0.10f
        const val MAX_PREVIEW_OPACITY = 0.90f
        const val PREVIEW_OPACITY_STEP = 0.10f
        /** Candidates shown on one inner-ring page. */
        const val INNER_PAGE_SIZE = 12
        /** How many candidates are fetched per pinyin buffer (spanning all pages). */
        const val MAX_CANDIDATES = 120
        /** Symbols per page (keeps every bubble large enough to read). */
        const val SYMBOL_PAGE_SIZE = 9
        const val SYMBOL_PAGES = 3
        /** Digit/symbol keys per page. */
        const val DIGIT_PAGE_SIZE = 10
        const val DIGIT_PAGES = 2
    }
}