package com.smartys.iptv

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.Normalizer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.xml.stream.XMLInputFactory
import javax.xml.stream.XMLStreamConstants

// Long = epoch milliseconds (UTC). XMLTV-Timestamps mit Offset werden auf UTC normalisiert.
data class XmltvProgramme(
    val start: Long,
    val stop: Long,
    val title: String,
    val desc: String?
)

/**
 * Gemeinsames XMLTV-EPG fuer Provider und freies Panel-Backup.
 *
 * - Provider zuerst; panel.smartys.tech/epg/DE.xml ergaenzt zusaetzlich alle
 *   einzeln fehlenden Sender und ersetzt niemals vorhandene Provider-Daten.
 * - StAX-Streaming statt DOM, damit auch grosse XML-Dateien auf Desktop/Windows
 *   nicht als kompletter Dokumentenbaum im Speicher liegen.
 * - Senderzuordnung: exakte channel-id, dann display-name/Name, dann Aliasse.
 * - Provider-Cache per SHA-256 der Quelle getrennt; Zugangsdaten stehen nie im
 *   Dateinamen. Das Panel-Backup hat einen eigenen 24-h-Cache.
 */
object XmltvEpg {
    private data class Source(
        val byId: Map<String, List<XmltvProgramme>> = emptyMap(),
        val byName: Map<String, List<XmltvProgramme>> = emptyMap(),
    )

    private data class Parsed(
        val byId: Map<String, List<XmltvProgramme>>,
        val channelNames: Map<String, String>,
    )

    @Volatile private var provider = Source()
    @Volatile private var fallback = Source()
    @Volatile private var loaded = false
    @Volatile private var fallbackLoaded = false
    @Volatile private var providerLoading = false
    @Volatile private var fallbackLoading = false

    var lastRefreshMs: Long = 0
        private set

    private val aliases = mapOf(
        "ard" to "daserste",
        "erstes" to "daserste",
        "skycinemapremieren" to "skycinemapremiere",
        "deluxemusik" to "deluxemusic",
    )

    fun isReady(): Boolean = loaded || fallbackLoaded
    fun hasProviderData(): Boolean = provider.byId.isNotEmpty()
    fun hasFallbackData(): Boolean = fallback.byId.isNotEmpty()

    private fun cacheDir(): File {
        val d = File(System.getProperty("user.home"), ".smartys-iptv/cache")
        d.mkdirs()
        return d
    }

    private fun cacheKey(url: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(url.toByteArray(Charsets.UTF_8))
        return digest.take(16).joinToString("") { "%02x".format(it) }
    }

    private fun download(url: String, target: File) {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15_000
        conn.readTimeout = 90_000
        conn.setRequestProperty("User-Agent", "SmartysIPTV-Desktop/2.4")
        conn.setRequestProperty("Accept-Encoding", "identity")
        try {
            if (conn.responseCode !in 200..299) {
                throw java.io.IOException("EPG HTTP ${conn.responseCode}")
            }
            conn.inputStream.use { input ->
                target.outputStream().use { input.copyTo(it, 1 shl 16) }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun replaceFile(tmp: File, cache: File) {
        try {
            java.nio.file.Files.move(
                tmp.toPath(), cache.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
        } catch (_: Exception) {
            tmp.copyTo(cache, overwrite = true)
            tmp.delete()
        }
    }

    suspend fun ensureLoaded(xmltvUrl: String, forceRefresh: Boolean = false): Boolean =
        withContext(Dispatchers.IO) {
            if (loaded && !forceRefresh) return@withContext true
            if (providerLoading) return@withContext loaded
            providerLoading = true
            try {
                val key = cacheKey(xmltvUrl)
                val cache = File(cacheDir(), "xmltv-$key.xml")
                val stale = !cache.exists() ||
                    System.currentTimeMillis() - cache.lastModified() > 12 * 3600 * 1000L
                if (forceRefresh || stale) {
                    val tmp = File(cacheDir(), "xmltv-$key.xml.part")
                    try {
                        download(xmltvUrl, tmp)
                        if (tmp.length() == 0L) throw java.io.IOException("Provider-EPG ist leer")
                        replaceFile(tmp, cache)
                    } finally {
                        tmp.delete()
                    }
                }
                val parsed = parse(cache)
                if (parsed.byId.isEmpty()) throw java.io.IOException("Provider-EPG enthaelt keine Sendungen")
                provider = toSource(parsed)
                loaded = true
                lastRefreshMs = System.currentTimeMillis()
                true
            } catch (_: Exception) {
                // Auch ein abgelaufener Cache ist besser als gar kein EPG.
                val cache = File(cacheDir(), "xmltv-${cacheKey(xmltvUrl)}.xml")
                val recovered = runCatching {
                    if (!cache.exists()) return@runCatching false
                    val parsed = parse(cache)
                    if (parsed.byId.isEmpty()) return@runCatching false
                    provider = toSource(parsed)
                    true
                }.getOrDefault(false)
                loaded = recovered
                recovered
            } finally {
                providerLoading = false
            }
        }

    /** Freies Backup vom eigenen Panel; Laendercode bleibt dynamisch. */
    suspend fun loadFallback(country: String = "DE", forceRefresh: Boolean = false): Boolean =
        withContext(Dispatchers.IO) {
            if (fallbackLoaded && !forceRefresh) return@withContext true
            if (fallbackLoading) return@withContext fallbackLoaded
            fallbackLoading = true
            val land = country.uppercase(Locale.ROOT).filter { it.isLetter() }.ifEmpty { "DE" }
            try {
                val cache = File(cacheDir(), "panel-$land.xml")
                val stale = !cache.exists() ||
                    System.currentTimeMillis() - cache.lastModified() > 24 * 3600 * 1000L
                if (forceRefresh || stale) {
                    val tmp = File(cacheDir(), "panel-$land.xml.part")
                    try {
                        download("https://panel.smartys.tech/epg/$land.xml", tmp)
                        if (tmp.length() == 0L) throw java.io.IOException("Panel-EPG ist leer")
                        replaceFile(tmp, cache)
                    } finally {
                        tmp.delete()
                    }
                }
                val parsed = parse(cache)
                if (parsed.byId.isEmpty()) throw java.io.IOException("Panel-EPG enthaelt keine Sendungen")
                fallback = toSource(parsed)
                fallbackLoaded = true
                lastRefreshMs = System.currentTimeMillis()
                true
            } catch (_: Exception) {
                val cache = File(cacheDir(), "panel-$land.xml")
                val recovered = runCatching {
                    if (!cache.exists()) return@runCatching false
                    val parsed = parse(cache)
                    if (parsed.byId.isEmpty()) return@runCatching false
                    fallback = toSource(parsed)
                    true
                }.getOrDefault(false)
                fallbackLoaded = recovered
                recovered
            } finally {
                fallbackLoading = false
            }
        }

    private fun parse(file: File): Parsed {
        val byId = HashMap<String, MutableList<XmltvProgramme>>()
        val channelNames = HashMap<String, String>()
        val factory = XMLInputFactory.newFactory()
        runCatching { factory.setProperty(XMLInputFactory.SUPPORT_DTD, false) }
        runCatching { factory.setProperty("javax.xml.stream.isSupportingExternalEntities", false) }

        FileInputStream(file).use { fis ->
            val r = factory.createXMLStreamReader(fis, "utf-8")
            var channelElement: String? = null
            var programmeChannel: String? = null
            var curStart = 0L
            var curStop = 0L
            var inDisplayName = false
            var inTitle = false
            var inDesc = false
            val displayName = StringBuilder()
            val title = StringBuilder()
            val desc = StringBuilder()

            while (r.hasNext()) {
                when (r.next()) {
                    XMLStreamConstants.START_ELEMENT -> when (r.localName) {
                        "channel" -> channelElement = r.getAttributeValue(null, "id")
                        "display-name" -> {
                            inDisplayName = true
                            displayName.setLength(0)
                        }
                        "programme" -> {
                            programmeChannel = r.getAttributeValue(null, "channel")
                            curStart = parseXmltvTime(r.getAttributeValue(null, "start"))
                            curStop = parseXmltvTime(r.getAttributeValue(null, "stop"))
                            title.setLength(0); desc.setLength(0)
                        }
                        "title" -> inTitle = true
                        "desc" -> inDesc = true
                    }
                    XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA -> {
                        if (inDisplayName) displayName.append(r.text)
                        if (inTitle) title.append(r.text)
                        if (inDesc) desc.append(r.text)
                    }
                    XMLStreamConstants.END_ELEMENT -> when (r.localName) {
                        "display-name" -> {
                            val id = channelElement
                            val name = displayName.toString().trim()
                            if (id != null && name.isNotEmpty() && !channelNames.containsKey(id)) {
                                channelNames[id] = name
                            }
                            inDisplayName = false
                        }
                        "channel" -> channelElement = null
                        "title" -> inTitle = false
                        "desc" -> inDesc = false
                        "programme" -> {
                            val ch = programmeChannel
                            val programmeTitle = title.toString().trim()
                            if (ch != null && programmeTitle.isNotEmpty() && curStart > 0) {
                                byId.getOrPut(ch) { mutableListOf() }.add(
                                    XmltvProgramme(
                                        curStart, curStop, programmeTitle,
                                        desc.toString().trim().ifEmpty { null },
                                    )
                                )
                            }
                            programmeChannel = null
                            inTitle = false; inDesc = false
                        }
                    }
                }
            }
            r.close()
        }
        byId.values.forEach { list -> list.sortBy { it.start } }
        return Parsed(byId, channelNames)
    }

    private fun toSource(parsed: Parsed): Source {
        val byName = HashMap<String, MutableList<XmltvProgramme>>()
        // Manche Provider verwenden bereits den Klartextnamen als channel-id.
        parsed.byId.keys.forEach { id ->
            val key = normName(id)
            if (key.isNotEmpty()) byName[key] = parsed.byId[id]!!.toMutableList()
        }
        // XMLTV display-name ist die wichtige Zuordnung fuer das Panel-EPG.
        parsed.channelNames.forEach { (id, name) ->
            val programmes = parsed.byId[id] ?: return@forEach
            val key = normName(name)
            if (key.isNotEmpty()) byName[key] = programmes.toMutableList()
        }
        return Source(parsed.byId, byName)
    }

    private fun parseXmltvTime(s: String?): Long = try {
        if (s == null) 0L else {
            val core = s.substringBefore(" ").take(14)
            val tzSecs: Int = when {
                "+" in s -> s.substringAfterLast("+").let { o ->
                    (o.take(2).toIntOrNull() ?: 0) * 3600 + (o.drop(2).take(2).toIntOrNull() ?: 0) * 60
                }
                "-" in s.substring(9.coerceAtMost(s.length)) -> s.substringAfterLast("-").let { o ->
                    -((o.take(2).toIntOrNull() ?: 0) * 3600 + (o.drop(2).take(2).toIntOrNull() ?: 0) * 60)
                }
                else -> 0
            }
            val fmt = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)
            fmt.timeZone = TimeZone.getTimeZone("UTC")
            fmt.parse(core)?.time?.minus(tzSecs * 1000L) ?: 0L
        }
    } catch (_: Exception) { 0L }

    fun normName(n: String): String {
        var value = DisplayTitle.clean(n).lowercase(Locale.ROOT)
        value = Normalizer.normalize(value, Normalizer.Form.NFD)
            .replace(Regex("\\p{Mn}+"), "")
            .replace("ß", "ss")
        value = value.replace(Regex("[^a-z0-9]+"), " ").trim()
        val tokens = value.split(" ").filter { it.isNotBlank() }.toMutableList()
        val laender = setOf(
            "de", "at", "ch", "tr", "uk", "us", "usa", "nl", "be", "pl",
            "fr", "it", "es", "pt", "cz", "sk", "hu", "ro", "bg", "gr",
        )
        if (tokens.size > 1 && tokens.first() in laender) tokens.removeAt(0)
        val quality = setOf("hd", "fhd", "sd", "uhd", "4k", "8k", "fullhd", "h265", "hevc")
        while (tokens.isNotEmpty() && tokens.last() in quality) tokens.removeAt(tokens.lastIndex)
        return tokens.joinToString("")
    }

    private fun named(source: Source, channelName: String?): List<XmltvProgramme> {
        if (channelName.isNullOrBlank()) return emptyList()
        val key = normName(channelName)
        if (key.isEmpty()) return emptyList()
        return source.byName[key]
            ?: aliases[key]?.let { source.byName[it] }
            ?: emptyList()
    }

    /** Erst exakte ID; wenn dort nichts liegt, Name und Alias — auch bei vorhandener ID. */
    fun programmesFor(channelId: String?, channelName: String?): List<XmltvProgramme> {
        if (!channelId.isNullOrBlank()) {
            provider.byId[channelId]?.let { if (it.isNotEmpty()) return it }
            fallback.byId[channelId]?.let { if (it.isNotEmpty()) return it }
        }
        val providerNamed = named(provider, channelName)
        if (providerNamed.isNotEmpty()) return providerNamed
        val fallbackNamed = named(fallback, channelName)
        if (fallbackNamed.isNotEmpty()) return fallbackNamed
        // Falls nur eine textuelle channel-id vorliegt, darf auch sie als Name dienen.
        if (!channelId.isNullOrBlank()) {
            val providerIdName = named(provider, channelId)
            if (providerIdName.isNotEmpty()) return providerIdName
            return named(fallback, channelId)
        }
        return emptyList()
    }

    fun programmesFor(channelId: String?): List<XmltvProgramme> = programmesFor(channelId, null)

    fun programmesForName(channelName: String?): List<XmltvProgramme> {
        val direct = named(provider, channelName)
        return direct.ifEmpty { named(fallback, channelName) }
    }

    fun getNowAndNext(
        channelId: String?,
        channelName: String?,
        now: Long = System.currentTimeMillis(),
    ): Pair<XmltvProgramme?, XmltvProgramme?> = nowAndNextFrom(programmesFor(channelId, channelName), now)

    fun getNowAndNext(
        channelId: String?,
        now: Long = System.currentTimeMillis(),
    ): Pair<XmltvProgramme?, XmltvProgramme?> = getNowAndNext(channelId, null, now)

    fun fallbackNowAndNext(
        channelName: String?,
        now: Long = System.currentTimeMillis(),
    ): Pair<XmltvProgramme?, XmltvProgramme?> = nowAndNextFrom(named(fallback, channelName), now)

    private fun nowAndNextFrom(progs: List<XmltvProgramme>, now: Long): Pair<XmltvProgramme?, XmltvProgramme?> {
        if (progs.isEmpty()) return null to null
        var lo = 0
        var hi = progs.size - 1
        var cur: XmltvProgramme? = null
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (progs[mid].start <= now) {
                cur = progs[mid]
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        if (cur != null && cur.stop in 1..now) cur = null
        val next = if (cur != null) {
            val byStop = progs.indexOfFirst { cur.stop > 0 && it.start >= cur.stop }
            if (byStop >= 0) progs[byStop] else progs.getOrNull(progs.indexOf(cur) + 1)
        } else {
            progs.getOrNull(progs.indexOfFirst { it.start > now })
        }
        return cur to next
    }

    fun hhmm(epoch: Long): String = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(epoch))

    /** Profil-/Line-Wechsel: nur RAM verwerfen, Datei-Caches bleiben pro Quelle getrennt. */
    fun reset() {
        provider = Source()
        fallback = Source()
        loaded = false
        fallbackLoaded = false
    }

    /** Manueller Cache-Reset: EPG und Senderlogos loeschen, niemals Downloads/Aufnahmen. */
    fun clearCache() {
        reset()
        cacheDir().listFiles()?.forEach { file ->
            val name = file.name
            val epgFile = name == "xmltv.xml" || name == "epg_pw_de.xml" ||
                name.startsWith("xmltv-") || name.startsWith("panel-")
            if (file.isFile && epgFile) file.delete()
        }
        File(cacheDir(), "logos").listFiles()?.forEach { file ->
            if (file.isFile) file.delete()
        }
    }
}
