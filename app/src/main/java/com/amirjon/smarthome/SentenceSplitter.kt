package com.amirjon.smarthome

/**
 * Turns a stream of text chunks into complete, speakable sentences so text-to-speech can start
 * as soon as the first sentence exists instead of waiting for the whole answer.
 *
 * Pure Kotlin (no Android classes) so it can be unit-tested on the JVM.
 *
 * - Boundaries: . ! ? … and newlines, but not decimals (3.5), abbreviations (Dr.), initials (J.).
 * - Very long sentences are split at a comma/colon so speech starts sooner.
 */
class SentenceSplitter(
    /** Split the very first sentence at a clause break once it is this long (faster first audio). */
    private val earlyClauseChars: Int = 70,
    /** A clause must be at least this long to be spoken on its own. */
    private val minClause: Int = 24,
    /** Any sentence longer than this is split at a clause break. */
    private val maxSentence: Int = 180
) {
    private val buf = StringBuilder()
    private var emittedAny = false

    private val terminators = ".!?…。！？"
    private val closers = "\"'”’)]»"
    private val clauseBreaks = ",;:—–"

    private val abbreviations = setOf(
        "mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "vs", "etc", "no", "approx",
        "e.g", "i.e", "г", "гг", "т.е", "т.д", "т.к", "т.п", "им", "ул", "стр", "рис", "kv", "tel"
    )

    fun feed(chunk: String): List<String> {
        if (chunk.isEmpty()) return emptyList()
        buf.append(chunk)
        return drain(final = false)
    }

    /** Call when the stream ends: returns whatever is left, even without final punctuation. */
    fun flush(): List<String> = drain(final = true)

    fun reset() {
        buf.setLength(0)
        emittedAny = false
    }

    private fun drain(final: Boolean): List<String> {
        val out = ArrayList<String>()
        while (true) {
            val cut = findCut(final)
            if (cut <= 0) break
            val s = buf.substring(0, cut).trim()
            buf.delete(0, cut)
            if (s.isNotEmpty()) {
                out += s
                emittedAny = true
            }
        }
        if (final) {
            val rest = buf.toString().trim()
            buf.setLength(0)
            if (rest.isNotEmpty()) {
                out += rest
                emittedAny = true
            }
        }
        return out
    }

    /** Index just after the first complete sentence in the buffer, or -1 if there is none yet. */
    private fun findCut(final: Boolean): Int {
        val n = buf.length
        var i = 0
        while (i < n) {
            val c = buf[i]
            if (c == '\n') return if (i == 0) 1 else i + 1
            if (terminators.indexOf(c) >= 0) {
                var j = i + 1
                while (j < n && (terminators.indexOf(buf[j]) >= 0 || closers.indexOf(buf[j]) >= 0)) j++
                if (j >= n) {
                    // Terminator at the very end: only certain once the stream is finished.
                    if (final) return n
                    break
                }
                if (buf[j].isWhitespace()) {
                    if (c == '.' && j == i + 1 && isAbbreviation(i)) {
                        i = j
                        continue
                    }
                    return j
                }
                i = j
                continue
            }
            i++
        }
        return clauseCut(n)
    }

    private fun clauseCut(n: Int): Int {
        val wantEarly = !emittedAny && n >= earlyClauseChars
        val tooLong = n >= maxSentence
        if (!wantEarly && !tooLong) return -1
        var k = n - 2
        while (k >= minClause) {
            if (clauseBreaks.indexOf(buf[k]) >= 0 && buf[k + 1] == ' ') return k + 1
            k--
        }
        return -1
    }

    private fun isAbbreviation(dotIndex: Int): Boolean {
        var s = dotIndex
        while (s > 0 && !buf[s - 1].isWhitespace() && buf[s - 1] != '(' && buf[s - 1] != '"') s--
        val token = buf.substring(s, dotIndex)
        if (token.isEmpty()) return false
        if (token.length == 1 && token[0].isLetter() && token[0].isUpperCase()) return true // initial: "J."
        return token.lowercase() in abbreviations
    }
}
