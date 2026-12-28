package com.tabisland

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Resources
import android.graphics.drawable.Drawable
import android.os.PersistableBundle

/** What must never show over the keyguard: message text, codes, and that something was copied. */
val SECRET = setOf("notif", "otp", "clip")

const val OTP_MS = 60_000L

/**
 * A one-time code from notification [note], in [app]'s name. It has the island to itself like a [Flash], but behind one:
 * a code that stays for a minute mustn't hold back messages. Never an activity, so it can't get into the bubble.
 * [real] is false for a demo, whose code is never copied.
 */
class Otp(
    val code: String,
    val note: String,
    val app: String,
    val icon: Drawable?,
    val until: Long,
    override val pkg: String?,
    override val open: PendingIntent?,
    val real: Boolean = true,
) : Live

/** Text was just copied: a chip that offers to share or clear it. It never knows what was copied. */
class Clip(val until: Long, val real: Boolean = true) : Live {
    override val pkg: String? get() = null
    override val open: PendingIntent? get() = null
}

/** For TalkBack, which would read "482913" as a number in the hundred thousands. */
fun spokenCode(code: String) = code.toList().joinToString(" ")

/** Copies [code], marked so that keyboards and the system's copy panel don't show it. Writing needs no focus; reading would. */
@SuppressLint("InlinedApi") // the extra is only a name, which Android 12 ignores
fun copyCode(ctx: Context, code: String) {
    val clip = ClipData.newPlainText("Code", code).apply {
        description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
    ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}

/**
 * Since Android 15 a listener the system doesn't trust gets this text instead of a notification with a code in it (see
 * README for the command that lifts it). Null where the system has no such text.
 */
@delegate:SuppressLint("DiscouragedApi") // not in the SDK: looked up by name or not at all
val hiddenText: String? by lazy {
    val r = Resources.getSystem()
    r.getIdentifier("redacted_notification_message", "string", "android").takeIf { it != 0 }?.let(r::getString)
}

// ---- finding the code. A miss costs nothing (the message card shows as always); a wrong number would be copied blindly,
// so every doubt is a no ----

private fun rx(pattern: String) = Regex(pattern, RegexOption.IGNORE_CASE)

// "482913", "123-456", "123 456", Google's "G-123456". Not part of a longer number, word, link or decimal
private val NUMBER = rx("""(?<![\w.,/@&=?₹$€£-])(?:[a-z]{1,2}-)?(\d{3}[- ]\d{3}|\d{4,6})(?![\w@])""")
// these say it by themselves; a bare "your code" needs the number right beside it
private val SURE = rx("""\botps?\b|\bone[- ]?time[- ](?:pass\w*|code|pin)\b|\bpasscode\b|\b2fa\b|""" +
    """\b(?:verification|verify|security|login|log-?in|sign-?in|access|authentication|authori[sz]ation|confirmation|delivery|pick-?up|ride|trip|start)[- ](?:code|pin)\b""")
private val VAGUE = rx("""\b(?:your|the)(?: [\w.&-]+){0,3} code\b|\b(?:use|enter)(?: the| this)? code\b|\bcode(?: is\b| ?:)""")
private val PROMO = rx("""\b(?:promo\w*|coupons?|vouchers?|discounts?|cash-?back|referral|refer|sale|gift|offers?|deals?|% off|off on|flat|zip|postal|area|pin ?code|dialing|error|status|country|product|dress)\b""")

private const val ID = """(?:order|booking|tracking|track|awb|shipment|consignment|parcel|package|invoice|bill|ticket|pnr|ref(?:erence)?|txn|transaction|utr|rrn|request|complaint|case|customer|user|member|policy|loan|folio|flight|train|coach|seat|bus|cab|taxi|vehicle|table|room|flat|gate|sector|ward|house|plot|block|pin ?code|pincode|zip|a/c|acct?|account|card|phone|mobile|number|no|id)"""
// the words right before a number that make it something else; "OTP no. 4829" is still a code
private val NOT_BEFORE = listOf(
    rx("""(?:₹|\brs\.?|\binr|\busd|\baed|\bamount|\bamt\.?|\bbalance|\bbal\.?|\bdue|\btotal|[$€£#+*]|\bpaid|\bpay|\bof|\bupto|\bup to)(?: of| is|:)? *$"""),
    rx("""(?<!\botp )(?<!\bcode )(?<!\bpin )\b$ID\.? *[#:-]? *$"""),
    rx("""(?<!\botp )(?<!\bcode )(?<!\bpin )\b(?:id|no\.?|number|ref|pnr|awb|utr|pincode|pin code)(?: is|:) *$"""),
    rx("""\b(?:withdraw\w*|transfer\w*|send(?:ing)?|spend\w*|deposit\w*|recharge|purchase|payment|worth|above|below|exceed\w*|device|model)(?: of)? *$"""),
    rx("""\b(?:ending|ends|end)(?: (?:in|with|on))? *[-:x*]* *$"""),
    rx("""\b(?:till|until|by|in|on|since|at|to|from|before|after|than|call|dial|sms|text|whatsapp|helpline|toll[- ]free|©|v|version|build|over|about|around|nearly|last|first|next|top) *$"""),
    Regex("""\d[-/:. ]$"""), // the end of a phone number, a date or a card number
)
private val NOT_AFTER = rx("""^(?: ?%| ?/-|[.,:/-]\d|[- ]\d{3}|\*|xx| ?(?:(?:rs|inr|usd)(?!\.? ?\d)|rupees?|points?|pts|coins?|credits?|km|kms|kg|gb|mb|m|mins?|minutes?|hours?|hrs?|h|days?|weeks?|months?|years?|secs?|seconds?|am|pm|a\.m|p\.m|people|users?|steps|likes|views|followers|orders?|items?|times|off|cr|crores?|lakhs?|jan\w*|feb\w*|mar(?:ch)?|apr\w*|may|june?|july?|aug\w*|sep\w*|oct\w*|nov\w*|dec\w*)\b)""")
private val YEAR = Regex("""(?:19|20)\d\d""")

// "OTP is", "code:", "use", "OTP - ": the number that follows is the code
private val SAYS_BEFORE = rx("""(?:\b(?:is|are|use|enter|share|quote)|[:=]|\b(?:otps?|code|passcode|password|pin)(?: *[-–—])?)\s*["'“‘*(\[<]*$""")
private val SAYS_AFTER = rx("""^["'”’*)\]>]*[ ,]*(?:is|as|to be used|to (?:log|sign|verify|complete|confirm|authenticate|proceed|reset|activate|register|continue|access)\w*|for (?:log|sign|verif)\w*|hai|ko)\b""")
private val OTP_BEFORE = rx("""(?:\botps?|\bcode|\bpasscode|\bpin|\bpassword)(?: is| no\.?| number|:| -)* *["'“‘*(\[<]*$""")
private val SENTENCE = Regex("""[.!?;](?=\s|$)|\n|\|""")
private const val NEAR = 40 // characters between a code and its word when nothing else links them
private const val NEXT_DOOR = 60 // and when they are in different sentences, or the title and the text

/**
 * The one-time code in a notification's [texts], digits only: 4 to 6 of them, near a word that says it is one. Null when
 * there is none, or more than one that could be it.
 */
fun findOtp(vararg texts: String): String? {
    val t = texts.filter { it.isNotBlank() }.distinct().joinToString("\n").replace(Regex("[\u00A0\u2009\u202F]"), " ")
    if (t.length > 2000) return null // a mail, not a code
    val sure = SURE.findAll(t).map { it.range }.toList()
    val words = sure + VAGUE.findAll(t).map { it.range }
    if (words.isEmpty()) return null
    val ends = SENTENCE.findAll(t).map { it.range.first }.toList()
    fun gap(a: IntRange, b: IntRange) = maxOf(a.first - b.last, b.first - a.last, 0)

    val tiers = List(3) { LinkedHashSet<String>() } // most certain first
    for (m in NUMBER.findAll(t)) {
        val before = t.substring(0, m.range.first)
        val after = t.substring(m.range.last + 1)
        if (NOT_AFTER.containsMatchIn(after) || NOT_BEFORE.any { it.containsMatchIn(before) }) continue
        val digits = m.groupValues[1].filter(Char::isDigit)
        val otpIs = OTP_BEFORE.containsMatchIn(before)
        if (YEAR.matches(digits) && !otpIs) continue
        val from = (ends.lastOrNull { it < m.range.first } ?: -1) + 1
        val to = ends.firstOrNull { it > m.range.last } ?: t.length
        if (PROMO.containsMatchIn(t.substring(from, to))) continue
        val says = otpIs || SAYS_BEFORE.containsMatchIn(before) || SAYS_AFTER.containsMatchIn(after)
        val own = words.filter { it.first in from until to }
        val near = words.minOf { gap(it, m.range) }
        when {
            own.isNotEmpty() && says -> tiers[0] += digits
            own.any { it in sure && gap(it, m.range) <= NEAR } -> tiers[1] += digits
            // a line of its own under "Your verification code", or "Use 482913 to log in. Never share an OTP"
            // (after it: a number above the words is the sender's own, "22395")
            own.isEmpty() && near <= NEXT_DOOR && (says || t.substring(from, to).trim().length <= m.value.length + 2 &&
                words.any { it.last < m.range.first }) -> tiers[2] += digits
        }
    }
    return tiers.firstOrNull { it.isNotEmpty() }?.singleOrNull()
}
