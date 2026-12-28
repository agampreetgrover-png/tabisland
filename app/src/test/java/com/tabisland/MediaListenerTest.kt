package com.tabisland

import android.app.Notification.Action
import android.app.Notification.CallStyle
import android.app.Notification.GROUP_ALERT_ALL
import android.app.Notification.GROUP_ALERT_CHILDREN
import android.app.Notification.GROUP_ALERT_SUMMARY
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaListenerTest {
    @Test fun onlyIncomingCallsRing() {
        assertTrue(isRinging(CallStyle.CALL_TYPE_INCOMING, fullScreen = false))
        assertFalse(isRinging(CallStyle.CALL_TYPE_ONGOING, fullScreen = true)) // dialing with CallStyle
        assertFalse(isRinging(CallStyle.CALL_TYPE_SCREENING, fullScreen = true))
        assertFalse(isRinging(CallStyle.CALL_TYPE_UNKNOWN, fullScreen = false)) // dialing without CallStyle
        assertTrue(isRinging(CallStyle.CALL_TYPE_UNKNOWN, fullScreen = true))
    }

    @Test fun groupMutingMatchesTheSystem() {
        assertTrue(groupMuted("g", summary = true, GROUP_ALERT_CHILDREN))
        assertFalse(groupMuted("g", summary = true, GROUP_ALERT_ALL)) // Gmail's summary pops
        assertFalse(groupMuted("g", summary = true, GROUP_ALERT_SUMMARY))
        assertTrue(groupMuted("g", summary = false, GROUP_ALERT_SUMMARY)) // Gmail's child stays quiet
        assertFalse(groupMuted("g", summary = false, GROUP_ALERT_ALL))
        assertFalse(groupMuted("g", summary = false, GROUP_ALERT_CHILDREN))
        assertFalse(groupMuted(null, summary = true, GROUP_ALERT_CHILDREN)) // no group: never muted
        assertFalse(groupMuted(null, summary = false, GROUP_ALERT_SUMMARY))
        assertTrue(groupMuted("g", summary = true, GROUP_ALERT_ALL, loudChild = true)) // child and summary both ALL: one card
    }

    @Test fun deliveriesShowMinutesNotPercent() {
        assertEquals("12m", eta("Your order is on the way", "Arriving in 12 mins"))
        assertEquals("10–15m", eta("Arriving in 10 - 15 minutes", ""))
        assertEquals("1h", eta("ETA 1 hr", ""))
        assertEquals("7:45 pm", eta("Arriving by 7:45 pm", ""))
        assertEquals("5m", eta("Arriving by 7:45 pm", "5 min away")) // minutes beat a clock time
        assertNull(eta("Downloading", "photo_2024.jpg")) // a download keeps its percent
        assertNull(eta("Administrator", "")) // "min" inside a word isn't a time
    }

    private fun order(vararg t: String) = eta(*t, delivery = true)

    @Test fun deliveryAppsWords() {
        assertEquals("12m", order("Ramesh is on the way", "Your Swiggy order is arriving in 12 mins"))
        assertEquals("9m", order("Order #48213", "Picked up from Burger King and will reach you in 9 minutes"))
        assertEquals("10–15m", order("Zomato", "Delivery in 10 to 15 min"))
        assertEquals("1h 5m", order("Instamart", "Arriving in 1 hr 5 mins"))
        assertEquals("1h 5m", order("Arriving in 1 hour and 5 minutes"))
        assertEquals("1–2h", order("Will be delivered in 1-2 hours"))
        assertEquals("8m", order("Blinkit", "Order confirmed • 8 mins")) // a time on its own, after the status
        assertEquals("6m", order("", "", "Zepto · 6 mins")) // sub text or a text line
        assertEquals("7m", order("₹349 order arriving in 7 mins"))
        assertEquals("7:45 pm", order("Your order will be delivered by 7:45\u202Fpm")) // Android's own narrow space
        assertEquals("8 pm", order("Arriving by 8 pm"))
        assertEquals("7:30–7:45 pm", order("Arriving between 7:30 - 7:45 pm"))
        assertEquals("8:05 pm", order("Order placed at 7:30 pm, arriving by 8:05 pm"))
        assertEquals("4m", order("Rider picked up your order", "4 mins away"))
        assertEquals("12m", order("Arriving in 12 mins", "Flat 50% off for 30 mins on your next order"))
    }

    @Test fun deliveryTextThatIsNoEta() {
        assertNull(order("Order placed 5 mins ago"))
        assertNull(order("Order placed at 7:30 pm"))
        assertNull(order("Burger King", "7:30 pm")) // when it was ordered or when it comes: it doesn't say
        assertNull(order("50% off for 30 mins"))
        assertNull(order("50% off if you order in the next 30 mins"))
        assertNull(order("Free delivery for the next 45 mins"))
        assertNull(order("Order delivered in 12 mins", "Rate your order"))
        assertNull(order("Delivered at 7:45 pm"))
        assertNull(order("Coupon valid for 20 mins"))
        assertNull(order("You can cancel in 1 min"))
        assertNull(order("Paid ₹120", "Min order ₹99"))
        assertNull(order("₹ 120 min order for free delivery"))
        assertNull(order("Order #45128 confirmed"))
        assertNull(order("Order 4512 min"))
        assertNull(order("Your rider is 2.5 km away", "300 m to go"))
        assertNull(order("Arriving tomorrow by 9 pm"))
        assertNull(order("Running 10 mins late"))
        assertNull(order("Your order is being packed"))
    }

    @Test fun downloadsKeepTheirPercent() {
        assertNull(eta("movie.mp4", "3 mins left"))
        assertNull(eta("Delivery notes.pdf", "12 MB of 40 MB, 3 mins left"))
        assertNull(eta("Uploading", "7:45 pm"))
        assertEquals("3m", eta("Your driver is 3 min away")) // a ride app isn't on the list, but says so
    }

    @Test fun chipAndSpokenTimes() {
        assertEquals("12m", shortTime("12 min"))
        assertEquals("1h 5m", shortTime("1 hr 5 min"))
        assertEquals("Gate 12", shortTime("Gate 12"))
        assertEquals("5 min ago", shortTime("5 min ago"))
        assertEquals("1 hour 5 minutes", spokenTime("1h 5m"))
        assertEquals("10–15 minutes", spokenTime("10–15m"))
        assertEquals("7:45 pm", spokenTime("7:45 pm"))
    }

    @Test fun recordersAreToldFromTimers() {
        val ui = "com.android.systemui"
        assertTrue(isRecording(ui, "screen_record", chrono = true, buttons = true))
        assertTrue(isRecording(ui, "screen_record", chrono = false, buttons = true))
        assertFalse(isRecording(ui, "screen_record", chrono = false, buttons = false)) // saving the file
        assertFalse(isRecording(ui, "BAT", chrono = true, buttons = true))
        assertTrue(isRecording("com.hecorat.screenrecorder.free", "main", chrono = true, buttons = true))
        assertFalse(isRecording("com.hecorat.screenrecorder.free", "main", chrono = false, buttons = true)) // idle toolbar
        assertFalse(isRecording("com.google.android.deskclock", "Stopwatch", chrono = true, buttons = true))
        assertFalse(isRecording("com.google.android.apps.recorder", "recording", chrono = true, buttons = true)) // voice
        assertFalse(isRecording("app", null, chrono = true, buttons = true))
    }

    @Test fun callButtonsByTitleOrSemantic() {
        fun role(t: String, s: Int = Action.SEMANTIC_ACTION_NONE) = callRole(t, s)
        assertEquals(CallRole.MUTE to false, role("Mute"))
        assertEquals(CallRole.MUTE to true, role("Unmute"))
        assertEquals(CallRole.MUTE to true, role("Un-mute"))
        assertEquals(CallRole.MUTE to false, role("Turn off microphone"))
        assertEquals(CallRole.MUTE to true, role("Turn on microphone"))
        assertEquals(CallRole.MUTE to false, role("म्यूट करें", Action.SEMANTIC_ACTION_MUTE)) // translated
        assertEquals(CallRole.MUTE to true, role("", Action.SEMANTIC_ACTION_UNMUTE))
        assertEquals(CallRole.SPEAKER to false, role("Speaker")) // doesn't say: not shown as on
        assertEquals(CallRole.SPEAKER to false, role("Turn speaker on")) // AOSP dialer
        assertEquals(CallRole.SPEAKER to true, role("Turn speaker off"))
        assertEquals(CallRole.HANG_UP to false, role("Hang up"))
        assertEquals(CallRole.HANG_UP to false, role("End call"))
        assertNull(role("Send message"))
        assertNull(role("Add call"))
        assertNull(role(""))
    }

    @Test fun ridesKeepTheirMinutes() {
        assertEquals("3m", eta("Pickup in 3 min"))
        assertEquals("8m", eta("Drop-off in 8 mins"))
        assertEquals("2m", eta("Meet your driver in 2 min"))
        assertEquals(null, eta("video.mp4", "3 mins left"))
    }

    @Test fun ridersTimeToTheRestaurantIsNotTheOrders() {
        for (t in listOf("Your rider will reach the restaurant in 5 mins", "Rider arriving at the store in 4 mins", "Ravi is 5 mins away from the restaurant",
            "Ravi is on the way to the restaurant, 6 mins")) assertEquals(t, null, eta(t, delivery = true))
        assertEquals("25m", eta("Rider will reach the restaurant in 5 mins. Delivery in 25 mins", delivery = true))
        assertEquals("12m", eta("Your order from Pizza Shop is arriving in 12 mins", delivery = true))
    }

    @Test fun aScreenedCallCanBeAnswered() {
        assertEquals(CallRole.ANSWER to false, callRole("Answer", 0))
        assertEquals(CallRole.HANG_UP to false, callRole("Hang up", 0))
    }
}
