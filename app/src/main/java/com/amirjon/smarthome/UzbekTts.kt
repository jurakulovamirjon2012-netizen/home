package com.amirjon.smarthome

import java.util.Locale

/**
 * Helps a Turkish text-to-speech voice read Uzbek (Latin) text. Numbers are written out as Uzbek
 * words and the Uzbek letters that Turkish does not have are respelled the way Turkish reads them.
 */
object UzbekTts {

    private val ones = arrayOf("nol", "bir", "ikki", "uch", "to'rt", "besh", "olti", "yetti", "sakkiz", "to'qqiz")
    private val tens = arrayOf("", "o'n", "yigirma", "o'ttiz", "qirq", "ellik", "oltmish", "yetmish", "sakson", "to'qson")

    fun forTurkishVoice(text: String): String {
        var s = numbersToWords(text)
        s = s.replace("°C", " daraja").replace("°", " daraja").replace("%", " foiz")
        s = s.lowercase(Locale.ROOT)
        // all apostrophe look-alikes -> plain '
        for (q in listOf("‘", "’", "ʻ", "ʼ", "`")) s = s.replace(q, "'")
        s = s.replace("o'", "o").replace("g'", "g")
        s = s.replace("sh", "ş").replace("ch", "ç")
        s = s.replace("q", "k").replace("x", "h").replace("j", "c").replace("w", "v")
        s = s.replace("'", "")
        return s
    }

    private fun words(n: Int): String = when {
        n < 10 -> ones[n]
        n < 100 -> tens[n / 10] + if (n % 10 > 0) " " + ones[n % 10] else ""
        n < 1000 -> (if (n / 100 == 1) "yuz" else ones[n / 100] + " yuz") +
            if (n % 100 > 0) " " + words(n % 100) else ""
        else -> (if (n / 1000 == 1) "bir ming" else words(n / 1000) + " ming") +
            if (n % 1000 > 0) " " + words(n % 1000) else ""
    }

    private fun digitsOneByOne(d: String) = d.map { ones[it - '0'] }.joinToString(" ")

    /** Replaces every number (also decimals like 25.3) with Uzbek words. */
    private fun numbersToWords(text: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < text.length) {
            if (text[i].isDigit()) {
                var j = i
                while (j < text.length && text[j].isDigit()) j++
                val whole = text.substring(i, j)
                var frac = ""
                if (j + 1 < text.length && (text[j] == '.' || text[j] == ',') && text[j + 1].isDigit()) {
                    var k = j + 1
                    while (k < text.length && text[k].isDigit()) k++
                    frac = text.substring(j + 1, k)
                    j = k
                }
                out.append(if (whole.length <= 6) words(whole.toInt()) else digitsOneByOne(whole))
                if (frac.isNotEmpty()) out.append(" nuqta ").append(digitsOneByOne(frac))
                i = j
            } else {
                out.append(text[i])
                i++
            }
        }
        return out.toString()
    }
}
