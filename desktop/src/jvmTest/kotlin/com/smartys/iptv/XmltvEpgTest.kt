package com.smartys.iptv

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class XmltvEpgTest {
    @Test
    fun providerDisplayNameUndAliasWerdenGefunden(): Unit = runBlocking {
        val oldHome = System.getProperty("user.home")
        val home = Files.createTempDirectory("smartys-epg-test").toFile()
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        try {
            System.setProperty("user.home", home.absolutePath)
            XmltvEpg.reset()
            val now = System.currentTimeMillis()
            val fmt = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val xml = """<?xml version="1.0" encoding="UTF-8"?>
                <tv>
                  <channel id="DasErste.de"><display-name>Das Erste</display-name></channel>
                  <programme channel="DasErste.de" start="${fmt.format(Date(now - 600_000))}" stop="${fmt.format(Date(now + 600_000))}">
                    <title>Tagesschau</title><desc>Nachrichten</desc>
                  </programme>
                  <programme channel="DasErste.de" start="${fmt.format(Date(now + 600_000))}" stop="${fmt.format(Date(now + 1_800_000))}">
                    <title>Danach</title>
                  </programme>
                </tv>""".trimIndent()
            server.createContext("/xmltv.php") { exchange ->
                val bytes = xml.toByteArray(Charsets.UTF_8)
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            server.start()
            val url = "http://127.0.0.1:${server.address.port}/xmltv.php?username=test&password=test"
            assertTrue(XmltvEpg.ensureLoaded(url, forceRefresh = true))
            val pair = XmltvEpg.getNowAndNext("fehlt-im-provider", "DE - ARD", now)
            assertEquals("Tagesschau", pair.first?.title)
            assertEquals("Danach", pair.second?.title)
            assertNotNull(XmltvEpg.programmesFor("DasErste.de", "Das Erste").firstOrNull())
        } finally {
            server.stop(0)
            XmltvEpg.clearCache()
            System.setProperty("user.home", oldHome)
            home.deleteRecursively()
        }
    }

    @Test
    fun panelFallbackEchterDownload() {
        org.junit.Assume.assumeTrue(System.getenv("SMARTYS_EPG_INTEGRATION") == "1")
        runBlocking {
            val oldHome = System.getProperty("user.home")
            val home = Files.createTempDirectory("smartys-panel-test").toFile()
            try {
                System.setProperty("user.home", home.absolutePath)
                XmltvEpg.reset()
                assertTrue(XmltvEpg.loadFallback(forceRefresh = true))
                assertTrue(XmltvEpg.hasFallbackData())
                val programme = XmltvEpg.programmesForName("DE - Das Erste HD")
                assertTrue(programme.isNotEmpty(), "Panel-EPG muss Das Erste per display-name finden")
                println("Panel-Integration: ${programme.size} Sendungen fuer Das Erste")
            } finally {
                XmltvEpg.clearCache()
                System.setProperty("user.home", oldHome)
                home.deleteRecursively()
            }
        }
    }

    @Test
    fun normNameEntferntLaenderUndQualitaetInternational() {
        assertEquals("daserste", XmltvEpg.normName("DE - Das Erste HD"))
        assertEquals("orf1", XmltvEpg.normName("[AT] ORF 1"))
        assertEquals("rtl", XmltvEpg.normName("[4K] DE - RTL UHD"))
        assertEquals("delay", XmltvEpg.normName("DELAY"))
    }
}
