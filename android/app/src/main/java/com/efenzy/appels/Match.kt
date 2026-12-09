package com.efenzy.appels

import java.text.Normalizer

/** Compréhension de la phrase dictée et rapprochement avec les contacts du répertoire. */
object Match {

    data class Parsed(val name: String, val subject: String)

    fun norm(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "").lowercase().trim()

    fun cleanTel(t: String): String =
        t.filter { it.isDigit() || it == '+' }.replace(Regex("^\\+33"), "0").replace(Regex("^0033"), "0")

    private val VERBS = Regex(
        "(?iu)^(?:cr[ée]+e?r?|ajoute[rz]?|nouvel(?:le)?|appel(?:le|er|ez)?|rappel(?:le|er|ez)?|note[rz]?|il faut appeler)\\s+"
    )
    private val PREFIX = Regex("(?iu)^(?:un appel (?:à|a)|appel (?:à|a))\\s+")
    private val SEP = Regex(
        "(?iu)\\s+(?:pour|au sujet d(?:e|u|es)|à propos d(?:e|u|es)|a propos d(?:e|u|es)|concernant|par rapport (?:à|a)u?)\\s+"
    )

    private fun cap(s: String): String =
        s.split(" ").joinToString(" ") { w ->
            w.split("-").joinToString("-") { p -> p.replaceFirstChar { it.titlecase() } }
        }

    /** « crée Chris pour béton » -> Parsed("Chris", "béton") */
    fun parse(text: String): Parsed? {
        var t = text.trim().trimEnd('.', '!', '?', ',', ';')
        t = VERBS.replaceFirst(t, "")
        t = PREFIX.replaceFirst(t, "")
        val m = SEP.find(t)
        val name = (if (m != null) t.substring(0, m.range.first) else t).trim()
        val subject = if (m != null) t.substring(m.range.last + 1).trim() else ""
        if (name.isEmpty()) return null
        return Parsed(cap(name), subject)
    }

    /** Version « sonore » d'un mot, pour tolérer les erreurs de dictée (Kris = Chris, Stéfane = Stéphane). */
    private fun phon(s: String): String =
        norm(s).replace("ph", "f").replace(Regex("[kq]"), "c").replace("y", "i").replace("h", "")
            .replace(Regex("(.)\\1+"), "$1").replace(Regex("[estx]+$"), "")

    private fun lev(a: String, b: String): Int {
        val d = Array(a.length + 1) { IntArray(b.length + 1) }
        for (i in 0..a.length) d[i][0] = i
        for (j in 0..b.length) d[0][j] = j
        for (i in 1..a.length) for (j in 1..b.length)
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
        return d[a.length][b.length]
    }

    private fun tokenScore(s: String, t: String): Int {
        if (s == t) return 90
        val ps = phon(s)
        val pt = phon(t)
        if (ps.isNotEmpty() && ps == pt) return 75                 // même son
        if (ps.length >= 3 && pt.startsWith(ps)) return 55         // Chris -> Christophe
        if (pt.length >= 3 && ps.startsWith(pt)) return 50
        val d = lev(s, t)
        if ((s.length >= 4 && d <= 1) || (s.length >= 7 && d <= 2)) return 45  // petite faute
        return 0
    }

    fun words(s: String): List<String> = norm(s).split(Regex("[\\s\\-'’.]+")).filter { it.isNotEmpty() }

    /**
     * Score de 0 à 100 entre le nom dicté et un contact.
     * [learned] = noms dictés déjà associés à ce contact par l'utilisateur.
     */
    fun score(spoken: String, contactName: String, learned: Collection<String>): Int {
        val n = norm(spoken)
        if (n in learned) return 100
        val known = words(contactName) + learned.flatMap { words(it) }
        val spokenWords = words(spoken)
        if (spokenWords.isEmpty()) return 0
        return spokenWords.minOf { s -> known.maxOfOrNull { t -> tokenScore(s, t) } ?: 0 }
    }
}
