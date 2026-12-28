package com.tabisland

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OtpTest {
    private fun yes(code: String, vararg t: String) = assertEquals(t.joinToString(" | "), code, findOtp(*t))
    private fun no(vararg t: String) = assertNull(t.joinToString(" | ") + " -> " + findOtp(*t), findOtp(*t))

    @Test fun banksAndUpi() {
        yes("482913", "VM-HDFCBK", "482913 is your OTP for txn of INR 1,500.00 at AMAZON on HDFC Bank Card ending 4321. Valid for 10 mins. Do not share it with anyone.")
        yes("739105", "AX-ICICIT", "OTP for transaction of Rs.2500 on ICICI Bank Card XX9012 is 739105. Never share OTP. Call 18002662 if not you.")
        yes("604482", "JD-SBIINB", "Dear Customer, 604482 is the OTP to log in to OnlineSBI. SBI never calls to ask for it.")
        yes("118204", "Your One Time Password (OTP) is: 118204. It expires at 18:30 on 28-12-2026.")
        yes("5521", "BHIM", "Use OTP 5521 to register for UPI on device ending 9988. Do not share.")
        yes("482913", "Bank", "Your OTP is 482913. Do not share it with anyone.")
        yes("903311", "KOTAKB", "Rs 4500 to be debited from a/c 7741. OTP: 903311. Ref no 556677.")
        yes("2024", "Bank", "Your OTP is 2024")
        yes("482913", "Bank", "OTP:482913")
        yes("991827", "UIDAI", "Your OTP for Aadhaar (XX1234) is 991827 (valid for 10 mins). Call 1947 for info.")
        yes("120934", "Bank", "Transaction of INR 4999 needs approval. OTP valid for 5 min: 120934")
    }

    @Test fun signInCodes() {
        yes("123456", "WhatsApp", "Your WhatsApp code: 123-456. Don't share this code with others")
        yes("123456", "Google", "G-123456 is your Google verification code.")
        yes("482913", "Your verification code", "482913")
        yes("482913", "Telegram", "Login code: 482913. Do not give this code to anyone, even if they say they are from Telegram!")
        yes("771204", "Signal", "Your Signal verification code is 771 204")
        yes("8812", "LinkedIn", "Enter code 8812 to sign in")
        yes("482913", "Aapka OTP 482913 hai. Kisi se share na karein")
        yes("482913", "Use 482913 to log in to Myntra. Never share your OTP")
        yes("482913", "<#> 482913 is your OTP. FA+9qCX9VSu")
    }

    @Test fun deliveriesAndRides() {
        yes("4821", "Swiggy", "Share OTP 4821 with your delivery partner to receive order #998877")
        yes("7730", "Amazon", "Your package with tracking id 334455 is out for delivery. Delivery OTP is 7730")
        yes("6402", "Uber", "Your ride PIN is 6402. PB 02 AB 1234 is arriving in 4 mins")
        yes("5519", "Rapido", "Start code: 5519")
        yes("9034", "Zomato", "Delivery PIN 9034. Pay Rs. 4500 on delivery")
    }

    @Test fun otherNumbersAreNotCodes() {
        no("Rahul", "meet at 1830, bring 4500")
        no("Swiggy", "Order 482913 is out for delivery")
        no("Swiggy", "Never share your OTP. Your order 482913 has been placed")
        no("HDFC", "Rs 48291 credited to a/c XX4321. Never share your OTP with anyone")
        no("HDFC", "OTP sent to your mobile number ending 4321")
        no("HDFC", "OTP sent to 98765 43210")
        no("SBI", "OTP will expire in 1000 seconds")
        no("SBI", "Fraud alert: nobody from the bank asks for an OTP. Call 1930")
        no("Bank", "Your security code expires on 28-12-2026")
        no("Bank", "Since 2019 we never ask for an OTP")
        no("Myntra", "Use code 5000 to get 20% off")
        no("Ajio", "Your promo code is 4455")
        no("India Post", "Your PIN code is 560001")
        no("Weather", "the area code is 0172")
        no("Bank", "OTP is not needed for payments below 5000 rupees")
        no("Bank", "Your OTP was used on 4829.50 INR")
        no("Shop", "Card 1234 5678 9012 3456 needs an OTP")
        no("Mom", "482913")
        no("IRCTC", "PNR 4512345678 Train 12952 DOJ 28-12-26 Coach B4 Seat 32. Do not share OTP with anyone")
        no("Cricket", "score 1524 for 3, your code to victory")
        no("Bank", "OTP valid till 14:35:20")
        no("Mom", "What was the OTP?")
        no("Bank", "OTP is 12345678") // eight digits: not one of ours
        no("Bank", "Your OTP is 1234, or OTP 5678") // which?
        no("", "")
    }

    @Test fun readDigitByDigit() = assertEquals("4 8 2 9 1 3", spokenCode("482913"))

    // ---- where it shows ----

    private val now = 1_000_000L
    private val all: (String) -> Boolean = { true }
    private val locked: (String) -> Boolean = { it !in SECRET }
    private fun code(until: Long = now + OTP_MS) = Otp("482913", "n", "Bank", null, until, "bank", null)
    private fun timers() {
        Island.setTimers("a", listOf(Timer("a", "", null, 5_000, true, "clock", null)))
        Island.setTimers("b", listOf(Timer("b", "", null, 90_000, true, "clock", null)))
    }

    @Before @After fun reset() {
        Island.onChange = null; Island.hold = false; Island.demo = null
        Island.call = null; Island.media = null; Island.otp = null; Island.clip = null
        Island.clearTimers(); Island.clearOngoing("")
        repeat(10) { Island.dismissFlash() }
        Island.top(now, on = all)
    }

    @Test fun aCodeHasTheIslandToItself() {
        timers()
        val c = code(); Island.otp = c
        assertSame(c, Island.top(now, on = all)); assertNull(Island.second)
        assertNull(idOf(c)) // nothing the bubble or a swipe could hold on to
        Island.cycle(1)
        assertSame(c, Island.top(now, on = all)); assertNull(Island.second)
        Island.otp = null
        assertTrue(Island.top(now, on = all) is Timer && Island.second is Timer)
    }

    @Test fun messagesAndCallsGoBeforeACode() {
        val c = code(); Island.otp = c; Island.clip = Clip(now + 5000)
        val t = System.currentTimeMillis()
        Island.post(Flash("notif", "Mom", "hi", until = t + 4000))
        assertTrue(Island.top(now, on = all) is Flash)
        Island.dismissFlash()
        assertSame(c, Island.top(now, on = all))
        val ring = Call("c", "Mom", "", null, emptyList(), null, "dialer", null)
        Island.call = ring
        assertSame(ring, Island.top(now, on = all))
        Island.call = null; Island.otp = null
        assertTrue(Island.top(now, on = all) is Clip)
    }

    @Test fun aCodeIsNeverOnTheLockScreenAndIsForgottenAfterAMinute() {
        val c = code(); Island.otp = c; Island.clip = Clip(now + 5000)
        assertNull(Island.top(now, on = locked))
        assertSame(c, Island.top(now, on = all)) // unlocked in time
        assertEquals(now + OTP_MS, expiry(c))
        Island.top(now + OTP_MS, on = locked) // also while nobody can see it
        assertNull(Island.otp); assertNull(Island.clip)
    }

    @Test fun theSendersNumberIsNotTheCode() {
        no("22395", "Your verification code is 12345678")
        no("567678", "Never share your OTP with anyone.")
        yes("482913", "567678", "Your OTP is 482913. Never share it")
    }

    @Test fun amountsAreNotTheCode() {
        no("Bank", "Enter the OTP to withdraw 5000 from the ATM"); no("Bank", "OTP to transfer 2500 was sent")
        no("Shop", "Cash to collect: 4500/-. Share OTP with the rider"); no("Shop", "Cash to collect: 4500 /-. Share OTP with the rider")
        yes("112233", "Transaction OTP: 112233 INR 4500.00"); yes("112233", "OTP 112233 Rs.4500 at Amazon")
        no("Bank", "OTP sent. 5000 INR due")
    }
}
