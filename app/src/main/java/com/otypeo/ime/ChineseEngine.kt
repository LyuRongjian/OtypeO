package com.otypeo.ime

import java.io.BufferedReader

/**
 * Offline pinyin candidate engine.
 *
 * The dictionary asset is sorted by descending word frequency. Each lookup does
 * two passes: exact full-pinyin matches first (so "hao" ranks 好/号 above longer
 * phrases), then prefix matches for partially typed pinyin ("h" -> 好/和/会...).
 */
class ChineseEngine internal constructor(
    private val pinyins: Array<String>,
    private val words: Array<String>,
) {
    val size: Int get() = words.size

    fun query(prefix: String, limit: Int = DEFAULT_LIMIT): List<String> {
        if (prefix.isEmpty() || limit <= 0) return emptyList()
        val out = ArrayList<String>(limit)
        val seen = HashSet<String>(limit * 2)

        for (i in pinyins.indices) {
            if (pinyins[i] == prefix) {
                val w = words[i]
                if (seen.add(w)) {
                    out.add(w)
                    if (out.size >= limit) return out
                }
            }
        }
        val prefixLen = prefix.length
        for (i in pinyins.indices) {
            val p = pinyins[i]
            if (p.length > prefixLen && p.startsWith(prefix)) {
                val w = words[i]
                if (seen.add(w)) {
                    out.add(w)
                    if (out.size >= limit) return out
                }
            }
        }
        return out
    }

    companion object {
        const val DEFAULT_LIMIT = 12

        fun load(reader: BufferedReader): ChineseEngine {
            val pinyins = ArrayList<String>(50000)
            val words = ArrayList<String>(50000)
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) continue
                val t1 = line.indexOf('\t')
                if (t1 <= 0) continue
                val t2 = line.indexOf('\t', t1 + 1)
                if (t2 <= t1 + 1) continue
                pinyins.add(line.substring(0, t1))
                words.add(line.substring(t2 + 1))
            }
            return ChineseEngine(pinyins.toTypedArray(), words.toTypedArray())
        }

        fun fromLines(lines: List<String>): ChineseEngine {
            val pinyins = ArrayList<String>(lines.size)
            val words = ArrayList<String>(lines.size)
            for (line in lines) {
                val parts = line.split('\t')
                if (parts.size < 3) continue
                pinyins.add(parts[0])
                words.add(parts[2])
            }
            return ChineseEngine(pinyins.toTypedArray(), words.toTypedArray())
        }
    }
}