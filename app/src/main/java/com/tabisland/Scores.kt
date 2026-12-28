package com.tabisland

/** Checked on Google Play: Cricbuzz, ESPNcricinfo. Google's sports scores come from [GOOGLE], along with all else it posts. */
internal val CRICKET_APPS = setOf("com.cricbuzz.android", "com.july.cricinfo")
internal const val GOOGLE = "com.google.android.googlequicksearchbox"

/**
 * What a live score or trip says in the island: [title] left of the camera, [text] right of it, [short] in the bubble,
 * [label] for TalkBack, [facts] as the card's last line. The lock… ones are all that may show behind the keyguard.
 */
class Reading(
    val title: String, val text: String, val short: String?, val label: String, val facts: String,
    val lockTitle: String, val lockText: String, val lockLabel: String,
)

private fun rx(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE)
private const val NAME = """[A-Z][\w&.'-]*(?: [A-Z][\w&.'-]*){0,3}"""
// runs/wickets. Not part of a date (12/3/26), a time, a price or a longer number
private val SCORE = Regex("""(?<![\d/.:,₹$-])(\d{1,3})([/-])(10|\d)(?![\d/:-]|\.\d)(?: ?d(?:ec)?\b)?(\*?)""")
// all out is often only the runs: "152 all out", "152 (18.3 ov)"
private val RUNS = Regex("""(?<![\d/.:,₹$&-])(\d{1,3})(\*?)(?= all out\b| ?\(\d{1,3}(?:\.[0-6])?(?:/\d{1,3})? ?ov)""", RegexOption.IGNORE_CASE)
private val OVERS_NEXT = rx("""^(?: all out)?[\s,·•|–-]*(?:(?:\(|in )?\s*(\d{1,3}(?:\.[0-6])?)(?:/\d{1,3})? ?ov(?:ers?|s)?\b|\((\d{1,3}(?:\.[0-6])?)(?:/\d{1,3})?\)|\(?ov(?:ers?|s)?[:. ]*(\d{1,3}(?:\.[0-6])?)|[(·•|,] ?(\d{1,2}\.[0-6])(?!\d))""")
private val OVERS_ANYWHERE = rx("""\bov(?:ers?|s)?[: ]*(\d{1,2}\.[0-6])\b|\b(\d{1,2}\.[0-6]) ?ov""")
private val TEAM_BEFORE = Regex("""($NAME)(?: (?:1st|2nd)(?: [Ii]nn\w*)?)?(\*?)\s*[:,–-]?\s*$""")
// "RSA v ENG 349-8": the score may be either's
private val VERSUS = Regex("""[A-Za-z] [Vv][Ss]?\.? $NAME\s*[:,–-]?\s*$""")
private val FIRST_INNINGS = Regex("""\s\d{1,3}(?:/\d{1,2})?(?: ?d(?:ec)?)?\s*(?:\([^)]*\))?\s*(?:&|and)\s*$""")
// words before "12/3" or "5/2" that make it a date, odds or a series, not a score
private val NOT_A_SCORE = rx("""\b(?:odds|bet|series|leads?|leading|led|dated?|on|at|by|from|day|match(?:es)?|rat(?:ed?|ings?)|pages?|parts?|""" +
    // whole names only: Sydney Thunder and the Sunrisers are teams
    """mon(?:day)?|tue(?:s(?:day)?)?|wed(?:nesday)?|thu(?:rs?(?:day)?)?|fri(?:day)?|sat(?:urday)?|sun(?:day)?|jan(?:uary)?|feb(?:ruary)?|mar(?:ch)?|""" +
    """apr(?:il)?|may|june?|july?|aug(?:ust)?|sept?(?:ember)?|oct(?:ober)?|nov(?:ember)?|dec(?:ember)?)[ :,.]*$""")
private val HEADING = setOf("live", "score", "scorecard", "update", "innings", "t20", "t20i", "odi", "test", "ipl", "wpl", "final", "stumps", "lunch", "tea", "break")
private val CRICKET = rx("""\b(?:overs?|ov|wkts?|wickets?|innings|batting|bowling|cricket|crr|rrr|run rate|yet to bat|t20i?|odi|stumps)\b""")
private val WON = Regex("""($NAME) (?:won|win|beat)\b(?! (?:the )?toss)([^.\n]*)""")
private val MARGIN = rx("""\bby (an innings|\d+ (?:runs?|wickets?|wkts?))\b""")
private val NO_WINNER = rx("""\b(?:match|game) (tied|drawn|abandoned)\b|\b(no result)\b""")

private class Score(val team: String, val runs: Int, val wickets: Int?, val overs: String?, val batting: Boolean) {
    val out get() = wickets == 10 || wickets == null
    val over get() = out || overs == "20" || overs == "50"
}

/**
 * The score in a cricket notification's words: "PBKS 142/3 (15.2 ov)", "IND 350 & 142-3", or its result. Of two teams
 * the one batting. [strict]: from an app that posts other things too, so something else must say it is cricket.
 */
internal fun cricket(texts: List<String>, strict: Boolean = false): Reading? {
    val t = texts.filter { it.isNotBlank() }.distinct().joinToString("\n")
    val hint = CRICKET.containsMatchIn(t)
    if (!strict || hint) result(t)?.let { return it }
    val found = ArrayList<Score>()
    for (m in (SCORE.findAll(t) + RUNS.findAll(t)).sortedBy { it.range.first }) {
        val wickets = if (m.groupValues.size > 3) m.groupValues[3].toInt() else null
        val runs = m.groupValues[1].toInt()
        val before = t.substring(0, m.range.first).substringAfterLast('\n')
        val overs = OVERS_NEXT.find(t.substring(m.range.last + 1))?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }
        val line = before.replace(FIRST_INNINGS, " ")
        val either = VERSUS.containsMatchIn(line) && !SCORE.containsMatchIn(before)
        val b = if (either) null else TEAM_BEFORE.find(line)
        val team = team(b?.groupValues?.get(1).orEmpty())
        val sure = overs != null || wickets == null
        if (runs < (wickets ?: 0) || !sure && (NOT_A_SCORE.containsMatchIn(before) || strict && !hint ||
                if (m.groupValues[2] == "-") team.isEmpty() && !either || runs < 11 else team.isEmpty() && !either && !hint)) continue
        val s = Score(team, runs, wickets, overs, m.value.endsWith("*") || b?.groupValues?.get(2) == "*")
        // the title, the text and the status chip repeat one score, each with more or less around it
        val i = found.indexOfFirst { it.runs == runs && it.wickets == wickets && (it.team == team || it.team.isEmpty() || team.isEmpty()) }
        if (i < 0) found += s else found[i].let { o ->
            found[i] = Score(o.team.ifEmpty { team }, runs, wickets, o.overs ?: overs, o.batting || s.batting) }
    }
    val s = found.firstOrNull { it.batting } ?: found.lastOrNull { !it.over } ?: found.lastOrNull() ?: return null
    val overs = s.overs ?: if (found.size == 1) OVERS_ANYWHERE.find(t)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() } else null
    val score = if (s.out) "${s.runs}" else "${s.runs}/${s.wickets}"
    val text = listOfNotNull(score, overs).joinToString(" · ")
    val label = listOfNotNull("${s.team} ${s.runs} ${if (s.out) "all out" else "for ${s.wickets}"}".trim(), overs?.let { "$it overs" }).joinToString(", ")
    return Reading(s.team, text, score, label, "", s.team, text, label) // a public score: the lock screen may have it
}

private fun result(t: String): Reading? {
    fun of(team: String, text: String) = "$team $text".trim().let { Reading(team, text, null, it, "", team, text, it) }
    for (m in WON.findAll(t)) {
        val margin = MARGIN.find(m.groupValues[2])?.groupValues?.get(1)?.replace(rx("wickets?"), "wkts")
        // "won" on its own must end the line: "won 5 of the last 6" is no result
        if (margin == null && (" won" !in m.value || m.groupValues[2].trim(' ', '!', ',').let { it.isNotEmpty() && it != "the match" })) continue
        val team = team(m.groupValues[1])
        if (team.isNotEmpty()) return of(team, if (margin != null) "won by $margin" else "won")
    }
    return NO_WINNER.find(t)?.let { m -> of("", if (m.groupValues[1].isEmpty()) "No result" else "Match ${m.groupValues[1].lowercase()}") }
}

private val IPL = mapOf("punjab kings" to "PBKS", "sunrisers hyderabad" to "SRH", "rajasthan royals" to "RR", "gujarat titans" to "GT")

/** "Live: South Africa" → "SA": as scoreboards write it, the pill has room for about six letters. */
private fun team(name: String): String {
    val words = name.split(' ').map { it.trim('.', '-', '\'') }.dropWhile { it.lowercase() in HEADING }.filter { it.isNotEmpty() }
    val women = words.lastOrNull()?.lowercase() == "women"
    val w = if (women) words.dropLast(1) else words
    val short = IPL[w.joinToString(" ").lowercase()] ?: when {
        w.size > 1 -> w.joinToString("") { it.take(1) }.uppercase()
        w.singleOrNull().orEmpty().length > 7 && '-' !in w[0] -> w[0].take(3).uppercase()
        else -> w.firstOrNull().orEmpty()
    }
    return if (women && short.isNotEmpty()) "$short-W" else short
}
