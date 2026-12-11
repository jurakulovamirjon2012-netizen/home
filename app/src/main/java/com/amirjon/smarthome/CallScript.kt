package com.amirjon.smarthome

/**
 * The words Ultron says out loud during a phone call, and the parsing of "call Dad and say ...".
 * Pure Kotlin (unit-tested). Languages: English, Russian and Uzbek.
 */
object CallScript {

    /** "Hi, I am Ultron, <user>'s assistant. <user> asked me to tell you: <message>." Said twice so it is not missed. */
    fun relay(lang: String, user: String, message: String): String {
        val u = user.ifBlank { "my owner" }
        val m = message.trim().trimEnd('.', '!', '?')
        return when (lang) {
            "ru" -> "Здравствуйте, я Ультрон, помощник $u. $u просил передать вам: $m. Повторяю: $m. До свидания."
            "uz" -> "Salom, men Ultronman, $u ning yordamchisiman. $u sizga shuni aytishimni so'radi: $m. Takrorlayman: $m. Xayr."
            else -> "Hi, I am Ultron, $u's assistant. $u asked me to tell you: $m. I repeat: $m. Goodbye."
        }
    }

    /** The warning spoken when the gas sensor reports a dangerous level. */
    fun gasWarning(lang: String, user: String, level: Int?): String {
        val u = user.ifBlank { "the owner" }
        val n = level?.toString()
        return when (lang) {
            "ru" -> "Внимание! Это Ультрон, помощник $u. В доме $u обнаружен опасный уровень газа" + (n?.let { ", показание $it" } ?: "") +
                ". Срочно проверьте дом, проветрите помещение и при необходимости вызовите экстренные службы. Повторяю: опасный уровень газа."
            "uz" -> "Diqqat! Men Ultronman, $u ning yordamchisiman. $u uyida xavfli darajadagi gaz aniqlandi" + (n?.let { ", ko'rsatkich $it" } ?: "") +
                ". Zudlik bilan uyni tekshiring, xonani shamollating va kerak bo'lsa favqulodda xizmatga qo'ng'iroq qiling. Takrorlayman: xavfli gaz."
            else -> "Warning! This is Ultron, $u's assistant. A dangerous gas level was detected in $u's home" + (n?.let { ", reading $it" } ?: "") +
                ". Please check the house immediately, ventilate the room, and call the emergency services if needed. I repeat: dangerous gas level."
        }
    }

    fun gasTest(lang: String): String = when (lang) {
        "ru" -> "Это проверочный звонок от Ультрона. Звонок при опасном уровне газа работает."
        "uz" -> "Bu Ultrondan sinov qo'ng'irog'i. Xavfli gaz haqida qo'ng'iroq ishlayapti."
        else -> "This is a test call from Ultron. The gas danger call works."
    }

    private val firstPerson = Regex("(?i)(^|[^\\p{L}])(i|i'm|im|me|my|mine|we|our|us|я|мне|мой|моя|моё|мои|мы|наш|men|menga|mening|biz)([^\\p{L}]|$)")

    /** True when the message talks as the user ("I will be late"), which would sound wrong coming from the assistant. */
    fun looksFirstPerson(message: String) = firstPerson.containsMatchIn(message)

    class CallAndSay(val who: String, val message: String)

    private val callAndSay = Regex(
        """(?i)^(?:please\s+)?(?:call|phone|ring|позвони|набери)\s+(?:my\s+|мо[еёй]му\s+)?(.+?)\s+(?:and\s+(?:say|tell(?:\s+(?:him|her|them))?)(?:\s+that)?|и\s+(?:скажи|передай)(?:\s+(?:ему|ей|что))*)\s+(.+)$"""
    )

    /** "call dad and say the plants are watered" -> (dad, the plants are watered). Null if it is not that shape. */
    fun split(text: String): CallAndSay? {
        val m = callAndSay.find(text.trim().trimEnd('.', '!', '?')) ?: return null
        val who = m.groupValues[1].trim()
        val msg = m.groupValues[2].trim().removePrefix("that ").removePrefix("что ").trim()
        return if (who.isNotEmpty() && who.split(" ").size <= 3 && msg.length >= 3) CallAndSay(who, msg) else null
    }
}
