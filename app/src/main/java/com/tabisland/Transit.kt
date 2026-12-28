package com.tabisland

import android.app.PendingIntent
import android.graphics.drawable.Drawable

/** Checked on Google Play: Uber, Ola, Rapido, IRCTC Rail Connect, ConfirmTkt, Where is my Train. */
internal val TRANSIT_APPS = setOf("com.ubercab", "com.olacabs.customer", "com.rapido.passenger", "cris.org.in.prs.ima",
    "com.confirmtkt.lite", "com.whereismytrain.android")

/** An [Ongoing]'s card: everything its notification says, and [locked], the pill it is behind the keyguard. */
class Detail(val title: String, val text: String, val facts: String, val locked: Ongoing)

/** What may show now: behind the keyguard no card, and a trip only its minutes. */
fun Live.guarded(locked: Boolean): Live = if (locked && this is Ongoing && card != null) card.locked else this

/** The activity for this reading; [title] and [text] are the notification's own, for the card. */
fun Reading.ongoing(key: String, pref: String, notifTitle: String, notifText: String, icon: Drawable?, accent: Int, level: Int?,
                    rank: Int, pkg: String?, open: PendingIntent?, base: Long? = null, countDown: Boolean = false): Ongoing {
    val locked = Ongoing(key, pref, lockTitle, lockText, icon, accent, level, rank, pkg, open, base, countDown = countDown,
        label = lockLabel, short = short)
    return Ongoing(key, pref, title, text, icon, accent, level, rank, pkg, open, base, countDown = countDown, label = label,
        short = short, card = Detail(notifTitle, notifText, facts, locked))
}

private fun rx(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE)
// upper case only, and only real state codes: "IN 10 AM 2026" is no plate
private const val STATE = "AN|AP|AR|AS|BR|CG|CH|DD|DL|DN|GA|GJ|HP|HR|JH|JK|KA|KL|LA|LD|MH|ML|MN|MP|MZ|NL|OD|OR|PB|PY|RJ|SK|TG|TN|TR|TS|UA|UK|UP|WB"
private val PLATE = Regex("""\b($STATE)[ -]?(\d{1,2})[ -]?([A-Z] ?[A-Z]{1,2}|[A-Z])[ -]?(\d{4})\b""")
private val BH = Regex("""\b(\d{2})[ -]?BH[ -]?(\d{4})[ -]?([A-Z]{1,2})\b""")
// a PIN code (411001) and a PNR are other numbers
private const val CODE = """(?:otp|(?:start |ride |trip )?pin(?! ?code)|(?:start|ride|trip) code)"""
private val PIN = rx("""\b$CODE\b(?: (?:is|to start(?: your)?(?: ride| trip)?(?: is)?))?[ :#-]*(\d{4,6})\b|\b(\d{4,6}) is (?:your|the) (?:\w+ )?$CODE\b""")
private const val SPAN = """(?:(\d{1,2}) ?h(?:ou)?r?s?(?![a-z])(?:,? *(?:and )?(\d{1,2}) ?m(?:in(?:ute)?s?)?(?![a-z]))?|(\d{1,3}) ?m(?:in(?:ute)?s?)?(?![a-z]))"""
private val LATE = rx("""\b(?:delayed|late|delay)(?: (?:by|of))?:? $SPAN|(?<![\d.,:])$SPAN (?:late|delay\w*)\b""")
private val PLATFORM = rx("""\b(?:platform|pf)(?: ?(?:no\b\.?|number|#))?[ :-]*(\d{1,2}[ab]?)\b""")
private val GATE = Regex("""\b[Gg](?:ate|ATE)(?: ?(?:[Nn]o\b\.?|#))?[ :-]*([A-Z]?\d{1,3}[A-Z]?)\b""")
private val CHIP = rx("""\d{1,3} ?m""")
private val HERE = rx("""\b(?:(?:has |have |is )?arrived|(?:is|are) here|is waiting|waiting for you|reached (?:your|the) (?:pick-?up|location)|arriving now)\b""")

/**
 * What a pill may show of a status chip. Not one with a PIN or code in it, as a pill that isn't a trip's is on the lock
 * screen too; from a [trip] app only a time, and from an [order] app no bare number, which is likely its code.
 */
internal fun chipText(chip: String, trip: Boolean, order: Boolean): String? = when {
    CHIP_CODE.containsMatchIn(chip) || startPin(chip) != null -> null
    trip -> if (CHIP.matches(chip.trim())) shortTime(chip) else eta(chip, delivery = true)
    order && BARE_CODE.matches(chip.trim()) -> null
    else -> shortTime(chip)
}
private val CHIP_CODE = rx("""\b(?:otp|pin|code|passcode)\b""")
private val BARE_CODE = Regex("""\d{4,6}""")

/** The one change worth a pop-up while the pill already counts down: the ride is outside. */
internal fun isHere(title: String, text: String) = HERE.containsMatchIn("$title\n$text")

/** "pb02-ab-1234" is written many ways; the pill's is "PB02 AB 1234", or "22 BH 1234 AA". */
internal fun plate(t: String): String? =
    PLATE.find(t)?.destructured?.let { (state, district, series, number) -> "$state$district ${series.replace(" ", "")} $number" }
        ?: BH.find(t)?.destructured?.let { (year, number, series) -> "$year BH $number $series" }

internal fun startPin(t: String): String? = PIN.find(t)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }

/**
 * A ride's or train's words: when it comes, the vehicle, the platform or gate, the delay. [chip] is Android 16's status
 * chip, which may hold anything, so only a time is taken from it. [percent] and [timed] (a running clock) stand in for a
 * missing time. Null when there is nothing of a trip in them. The start PIN is only ever in [Reading.facts], for the card.
 */
internal fun transit(app: String, chip: String?, texts: List<String>, percent: Int? = null, timed: Boolean = false): Reading? {
    val t = texts.filter { it.isNotBlank() }.distinct().joinToString("\n")
    val eta = chip?.trim()?.let { c -> if (CHIP.matches(c)) c.replace(" ", "").lowercase() else eta(c, delivery = true) }
        ?: eta(*texts.toTypedArray(), delivery = true)
    val plate = plate(t)
    val pin = startPin(t) ?: chip?.let(::startPin)
    val late = LATE.find(t)?.groupValues?.let { g ->
        val (h, m, only) = (1..3).map { g[it] + g[it + 3] }
        listOfNotNull(h.takeIf { it.isNotEmpty() }?.let { "${it}h" }, (m + only).takeIf { it.isNotEmpty() }?.let { "${it}m" }).joinToString(" ")
    }
    val platform = PLATFORM.find(t)?.groupValues?.get(1)?.uppercase()
    val gate = GATE.find(t)?.groupValues?.get(1)
    if (eta == null && plate == null && pin == null && late == null && platform == null && gate == null && percent == null && !timed) return null
    val place = platform?.let { "PF $it" } ?: gate?.let { "Gate $it" }
    val text = eta ?: late?.let { "$it late" } ?: percent?.takeIf { !timed }?.let { "$it%" }.orEmpty()
    fun say(vararg parts: String?) = parts.filter { !it.isNullOrEmpty() }.joinToString(", ")
    val time = eta?.let(::spokenTime)
    val spokenLate = late?.let { spokenTime(it) + " late" }
    return Reading(plate ?: place ?: "", text, eta, say(app, time, plate, platform?.let { "platform $it" }, gate?.let { "gate $it" }, spokenLate),
        listOfNotNull(eta, plate, pin?.let { "PIN $it" }, platform?.let { "Platform $it" }, gate?.let { "Gate $it" }, late?.let { "$it late" }).joinToString(" · "),
        "", eta.orEmpty(), say(app, time))
}

/** The card's text: every line the notification has, once, and none that a longer one already says. */
internal fun fullText(title: String, texts: List<String>): String {
    val lines = texts.flatMap { it.split('\n') }.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    return lines.filter { l -> l !in title && lines.none { it != l && l in it } }.joinToString("\n")
}
