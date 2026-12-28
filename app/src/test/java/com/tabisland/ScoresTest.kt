package com.tabisland

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScoresTest {
    private fun pill(vararg t: String, strict: Boolean = false) = cricket(t.toList(), strict)?.let { "${it.title} ${it.text}".trim() }

    @Test fun scoreAndOvers() {
        val r = cricket(listOf("PBKS 142/3 (15.2 ov)", "PBKS need 49 runs in 28 balls"))!!
        assertEquals("PBKS", r.title); assertEquals("142/3 · 15.2", r.text); assertEquals("142/3", r.short)
        assertEquals("PBKS 142 for 3, 15.2 overs", r.label)
        for (t in listOf("PBKS 142-3 (15.2)", "PBKS: 142/3 · 15.2", "Live: PBKS 142/3 in 15.2 overs", "PBKS 142/3 (15.2/20 ov)", "PBKS* 142/3, Ov 15.2",
            "PBKS 142/3 15.2 ov")) assertEquals(t, "PBKS 142/3 · 15.2", pill(t))
        assertEquals("PBKS 142/3 · 15.2", pill("PBKS 142/3", "Overs: 15.2, CRR 9.26"))
        assertEquals("PBKS 142/3 · 15.2", pill("142/3", "PBKS 142/3 (15.2 ov)")) // the chip repeats it
        assertEquals("IND 45/2", pill("IND 45-2"))
    }

    @Test fun theTeamBattingOfTwo() {
        assertEquals("PBKS 142/3 · 15.2", pill("RCB 190/5 (20 ov) vs PBKS 142/3 (15.2 ov)"))
        assertEquals("PBKS 142/3 · 15.2", pill("PBKS 142/3 (15.2 ov) vs RCB 190/5 (20 ov)"))
        assertEquals("PBKS 142/3 · 15.2", pill("PBKS 142/3 (15.2 ov)\nRCB 152 all out (18.3 ov)"))
        assertEquals("AUS 80/1", pill("AUS* 80/1, IND 350/7"))
        assertEquals("IND 142/3 · 40.1", pill("IND 350 & 142/3 (40.1 ov), AUS 280"))
        assertEquals("IND 142/3 · 15.2", pill("India Yet to bat? No: IND 142/3 (15.2 ov), Australia yet to bat"))
    }

    @Test fun allOut() {
        assertEquals("RCB 152 · 18.3", pill("RCB 152 all out (18.3 ov)"))
        assertEquals("RCB 152 · 18.3", pill("RCB 152/10 (18.3 ov)"))
        assertEquals("RCB 152 · 18.3", pill("RCB 152 (18.3 ov)"))
        assertEquals("RCB 152 all out, 18.3 overs", cricket(listOf("RCB 152/10 (18.3 ov)"))!!.label)
    }

    @Test fun longNamesAreShortened() {
        assertEquals("PBKS 10/0 · 1.2", pill("Punjab Kings 10/0 (1.2 ov)"))
        assertEquals("RCB 10/0 · 1.2", pill("Royal Challengers Bengaluru 10/0 (1.2 ov)"))
        assertEquals("SA 10/0 · 1.2", pill("South Africa 10/0 (1.2 ov)"))
        assertEquals("AUS 10/0 · 1.2", pill("Australia 10/0 (1.2 ov)"))
        assertEquals("India-W 10/0 · 1.2", pill("India Women 10/0 (1.2 ov)"))
    }

    @Test fun results() {
        assertEquals("PBKS won by 5 wkts", pill("PBKS won by 5 wickets", "RCB 190/5 (20 ov) PBKS 191/5 (19.2 ov)"))
        assertEquals("India won by 20 runs", pill("India beat Australia by 20 runs"))
        assertEquals("Match tied", pill("Match tied"))
        assertNull(cricket(listOf("PBKS won by 5 wickets"))!!.short)
        assertNull(pill("RCB won the toss and chose to field"))
        assertEquals("PBKS 10/0 · 1.2", pill("RCB won the toss", "PBKS 10/0 (1.2 ov)"))
    }

    @Test fun datesOddsAndOtherSportsAreNoScores() {
        for (t in listOf("Match on 12/3", "Sat 12/3, 7:30 PM", "Starts 12/3/2026", "IND vs AUS, March 12-3", "India odds 5/2", "India lead the series 2-1",
            "Bumrah 3/24", "PBKS vs RCB at 7:30 PM", "Offer 50% off")) assertNull(t, pill(t))
        for (t in listOf("Arsenal 2 - 1 Chelsea", "Arsenal 2-1 Chelsea", "Your trip on 12/3", "Lakers 98-9", "Arsenal won", "Yankees won by 3 runs")) assertNull(t, pill(t, strict = true))
        assertEquals("IND 142/3 · 15.2", pill("IND 142/3 (15.2)", strict = true))
    }

    @Test fun teamsNamedLikeDays() {
        assertEquals("ST 45/2", pill("Sydney Thunder 45/2")); assertEquals("SUN 120/4", pill("Sunrisers 120/4"))
        for (t in listOf("Thursday 12/3", "Sun 5/2", "December 12/3", "Series 2/1")) assertNull(t, pill(t))
    }

    @Test fun oneScoreForTwoTeamsNamesNeither() {
        for (t in listOf("RSA v ENG 349-8 92.4", "RSA vs ENG 349/8", "RSA V ENG: 349-8")) assertEquals(t, "349/8", pill(t))
        assertEquals("RSA 349/8", pill("RSA v ENG 349-8", "RSA 349/8")) // said elsewhere
        assertEquals("PBKS 142/3", pill("RCB 190/5 vs PBKS 142/3"))
    }
}
