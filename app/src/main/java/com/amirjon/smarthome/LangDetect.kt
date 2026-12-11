package com.amirjon.smarthome

/**
 * Small, dependency-free language guesser used to pick the right text-to-speech voice for each
 * spoken sentence (English, Russian, Uzbek Latin, Turkish and a few other common languages).
 * Pure Kotlin so it can be unit-tested on the JVM.
 */
object LangDetect {

    data class Result(val lang: String?, val score: Int, val words: Int)

    private val en = setOf(
        "the", "and", "is", "are", "you", "to", "of", "in", "it", "that", "this", "for", "on", "with",
        "i", "can", "your", "have", "turn", "turned", "light", "lights", "ok", "okay", "hello", "hi",
        "please", "sure", "what", "how", "my", "me", "not", "will", "was", "be", "at", "do", "now",
        "it's", "i'm", "here", "there", "weather", "music", "volume", "battery", "temperature",
        "currently", "sorry", "yes", "no", "done", "playing", "if", "or", "an", "a", "its", "which"
    )

    private val uz = setOf(
        "salom", "assalomu", "alaykum", "yaxshi", "rahmat", "iltimos", "ha", "yo'q", "yoq", "bor", "kerak",
        "mumkin", "nima", "qanday", "qayerda", "qachon", "kim", "nega", "uchun", "bilan", "va", "lekin",
        "ham", "bu", "shu", "men", "sen", "siz", "biz", "mening", "sizning", "chiroq", "yoqildi",
        "o'chirildi", "yoqdim", "o'chirdim", "harorat", "namlik", "daraja", "foiz", "hozir", "bugun",
        "ertaga", "soat", "xona", "uy", "musiqa", "ovoz", "balandlik", "qo'shiq", "bajarildi", "tayyor",
        "xato", "ulanish", "topilmadi", "yoqing", "o'chiring", "qiling", "qilaman", "bo'ladi", "emas",
        "juda", "yana", "ilova", "ob-havo", "havo", "bir", "ikki", "uch", "sizga", "yordam", "beraman",
        "mavjud", "ishlayapti", "yoqilgan", "o'chirilgan", "yoqilmoqda", "telefon", "zaryad", "quvvat"
    )

    private val tr = setOf(
        "ve", "bir", "bu", "için", "değil", "evet", "hayır", "merhaba", "nasıl", "tamam", "ışık",
        "açıldı", "kapatıldı", "lütfen", "teşekkürler", "ne", "neden", "çok", "daha", "ama", "var",
        "yok", "ben", "sen", "siz", "şu", "şimdi", "bugün", "yarın", "sıcaklık", "nem", "ile", "mi"
    )

    private val es = setOf(
        "el", "la", "los", "las", "de", "que", "y", "en", "un", "una", "es", "no", "por", "con", "para",
        "se", "hola", "gracias", "está", "luz", "puedo", "ayudarte", "cómo", "estás"
    )
    private val de = setOf(
        "der", "die", "das", "und", "ist", "nicht", "ich", "ein", "eine", "zu", "mit", "ja", "nein",
        "bitte", "danke", "licht", "hallo", "wie", "geht", "dir", "kann", "ihnen", "helfen"
    )
    private val fr = setOf(
        "le", "les", "des", "est", "et", "une", "je", "vous", "pas", "pour", "que", "bonjour", "merci",
        "lumière", "comment", "allez", "puis", "aider", "ça", "va"
    )

    private val latinSets = mapOf("en" to en, "uz" to uz, "tr" to tr, "es" to es, "de" to de, "fr" to fr)

    private val apostropheChars = "'`’‘ʻʼ"

    fun detect(text: String): Result {
        var letters = 0
        var cyr = 0
        var arabic = 0
        var cjk = 0
        var hangul = 0
        var devanagari = 0
        for (ch in text) {
            if (!ch.isLetter()) continue
            letters++
            when (ch.code) {
                in 0x0400..0x04FF -> cyr++
                in 0x0600..0x06FF -> arabic++
                in 0x3040..0x30FF -> cjk++
                in 0x4E00..0x9FFF -> cjk++
                in 0xAC00..0xD7AF -> hangul++
                in 0x0900..0x097F -> devanagari++
            }
        }
        if (letters == 0) return Result(null, 0, 0)
        val words = text.split(Regex("\\s+")).count { w -> w.any { it.isLetter() } }
        fun share(n: Int) = n * 2 > letters
        if (share(cyr)) return Result("ru", cyr, words)
        if (share(arabic)) return Result("ar", arabic, words)
        if (share(hangul)) return Result("ko", hangul, words)
        if (share(devanagari)) return Result("hi", devanagari, words)
        if (share(cjk)) {
            val kana = text.count { it.code in 0x3040..0x30FF }
            return Result(if (kana > 0) "ja" else "zh", cjk, words)
        }

        val tokens = Regex("[\\p{L}'’‘ʻʼ`-]+").findAll(text.lowercase()).map { normalizeToken(it.value) }.toList()
        if (tokens.isEmpty()) return Result(null, 0, words)

        val scores = HashMap<String, Int>()
        for ((code, set) in latinSets) {
            var s = 0
            for (t in tokens) if (t in set) s += 2
            scores[code] = s
        }

        // Uzbek Latin: o' / g' letters and q not followed by u.
        var uzExtra = 0
        for (t in tokens) {
            for (k in 0 until t.length - 1) {
                val a = t[k]
                if ((a == 'o' || a == 'g') && apostropheChars.indexOf(t[k + 1]) >= 0) uzExtra += 3
            }
            if (t.contains("sh") && t.contains('q')) uzExtra += 1
            val qi = t.indexOf('q')
            if (qi >= 0 && qi + 1 < t.length && t[qi + 1] != 'u') uzExtra += 1
        }
        scores["uz"] = (scores["uz"] ?: 0) + uzExtra

        // Turkish letters that do not exist in the other languages here.
        var trExtra = 0
        for (ch in text.lowercase()) if (ch == 'ğ' || ch == 'ı' || ch == 'ş') trExtra += 2
        scores["tr"] = (scores["tr"] ?: 0) + trExtra

        // German/French/Spanish accents are weak hints.
        var best: String? = null
        var bestScore = 0
        var second = 0
        for ((code, s) in scores) {
            if (s > bestScore) {
                second = bestScore
                bestScore = s
                best = code
            } else if (s > second) {
                second = s
            }
        }
        if (best == null || bestScore == 0 || bestScore == second) return Result(null, bestScore, words)
        return Result(best, bestScore, words)
    }

    private fun normalizeToken(t: String): String {
        var s = t.trim('-')
        for (q in "’‘ʻʼ`") s = s.replace(q, '\'')
        return s
    }
}
