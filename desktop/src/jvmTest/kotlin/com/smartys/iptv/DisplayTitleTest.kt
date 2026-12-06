package com.smartys.iptv

import kotlin.test.Test
import kotlin.test.assertEquals

class DisplayTitleTest {
    @Test
    fun internationaleLaenderUndTags() {
        val faelle = linkedMapOf(
            "DE - Das Erste HD" to "Das Erste HD",
            "[AT] ORF 1" to "ORF 1",
            "(CH) SRF 1" to "SRF 1",
            "|TR| Show TV" to "Show TV",
            "UK : BBC One" to "BBC One",
            "USA / CNN" to "CNN",
            "FR | TF1" to "TF1",
            "DE-RTL" to "RTL",
            "[4K] DE - RTL UHD" to "RTL UHD",
        )
        faelle.forEach { (raw, expected) ->
            assertEquals(expected, DisplayTitle.clean(raw), raw)
        }
    }

    @Test
    fun echteNamenBleiben() {
        listOf("DELAY", "DELUXE", "RTL2", "3sat", "BBC One", "CNN International").forEach {
            assertEquals(it, DisplayTitle.clean(it))
        }
    }
}
