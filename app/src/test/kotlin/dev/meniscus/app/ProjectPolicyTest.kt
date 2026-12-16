package dev.meniscus.app

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** Static policy gates: pure JVM, no device. They fail the build the moment a privacy/size promise is broken. */
class ProjectPolicyTest {

    private val appDir: File = listOf(File("."), File("app")).first { File(it, "src/main/AndroidManifest.xml").isFile }
    private val manifestFile = File(appDir, "src/main/AndroidManifest.xml")
    private val kotlinMain = File(appDir, "src/main/kotlin")

    private val android = "http://schemas.android.com/apk/res/android"
    private fun attr(e: Element, n: String) = e.getAttributeNS(android, n)

    private fun manifest(): Element {
        val f = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        return f.newDocumentBuilder().parse(manifestFile).documentElement
    }

    private fun mainSources(): List<File> = kotlinMain.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    @Test
    fun `permissions are exactly overlay and package-query - no network of any kind`() {
        val nodes = manifest().getElementsByTagName("uses-permission")
        val perms = (0 until nodes.length).map { attr(nodes.item(it) as Element, "name") }.toSet()
        assertEquals(setOf("android.permission.SYSTEM_ALERT_WINDOW", "android.permission.QUERY_ALL_PACKAGES"), perms)
    }

    @Test
    fun `application hardening flags`() {
        val app = manifest().getElementsByTagName("application").item(0) as Element
        assertEquals("false", attr(app, "allowBackup"))
        assertEquals("false", attr(app, "usesCleartextTraffic"))
        assertTrue(attr(app, "debuggable").isEmpty() || attr(app, "debuggable") == "false", "debuggable must not be set in the manifest")
    }

    @Test
    fun `only the launcher activity and the QS tile are exported, services are permission-guarded`() {
        val m = manifest()
        fun els(tag: String) = m.getElementsByTagName(tag).let { l -> (0 until l.length).map { l.item(it) as Element } }
        for (a in els("activity")) assertEquals(".MainActivity", attr(a, "name"), "unexpected activity")
        val services = els("service").associateBy { attr(it, "name") }
        val a11y = services.getValue(".MeniscusService")
        assertEquals("false", attr(a11y, "exported"))
        assertEquals("android.permission.BIND_ACCESSIBILITY_SERVICE", attr(a11y, "permission"))
        val tile = services.getValue(".MeniscusTileService")
        assertEquals("true", attr(tile, "exported"))
        assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", attr(tile, "permission"))
        assertEquals(setOf(".MeniscusService", ".MeniscusTileService"), services.keys)
        assertEquals(0, els("receiver").size + els("provider").size, "no receivers/providers are expected")
    }

    @Test
    fun `every component named in the manifest has a class`() {
        val names = mainSources().flatMap { f -> Regex("""class\s+(\w+)""").findAll(f.readText()).map { it.groupValues[1] }.toList() }.toSet()
        val m = manifest()
        for (tag in listOf("activity", "service")) {
            val l = m.getElementsByTagName(tag)
            for (i in 0 until l.length) assertTrue(attr(l.item(i) as Element, "name").removePrefix(".") in names, "missing class for ${attr(l.item(i) as Element, "name")}")
        }
    }

    @Test
    fun `no networking, web or debug-print APIs in production sources`() {
        val banned = Regex("""java\.net\.|javax\.net|okhttp|HttpURLConnection|android\.net\.http|android\.webkit|\bWebView\b|\bSocket\(|\bprintln\(|printStackTrace|Log\.[vi]\(""")
        val hits = mainSources().flatMap { f ->
            f.readLines().mapIndexedNotNull { i, line -> if (banned.containsMatchIn(line.substringBefore("//"))) "${f.name}:${i + 1}: ${line.trim()}" else null }
        }
        assertTrue(hits.isEmpty(), "forbidden API use:\n" + hits.joinToString("\n"))
    }

    @Test
    fun `every string resource referenced from xml exists`() {
        val defined = File(appDir, "src/main/res/values").walkTopDown().filter { it.extension == "xml" }
            .flatMap { Regex("""<string\s+name="(\w+)"""").findAll(it.readText()).map { m -> m.groupValues[1] } }.toSet()
        val xmls = File(appDir, "src/main/res").walkTopDown().filter { it.extension == "xml" && it.parentFile?.name != "values" }.toList() + manifestFile
        for (f in xmls) for (m in Regex("""@string/(\w+)""").findAll(f.readText().replace(Regex("<!--[\\s\\S]*?-->"), "")))
            assertTrue(m.groupValues[1] in defined, "${f.name} references missing @string/${m.groupValues[1]}")
    }

    @Test
    fun `build file keeps the runtime classpath empty and the SDK targets`() {
        val gradle = File(appDir, "build.gradle.kts").readText()
        val runtimeDeps = gradle.lines().map { it.trim() }.filter { Regex("""^(implementation|api|runtimeOnly|compileOnly)\(""").containsMatchIn(it) }
        assertTrue(runtimeDeps.isEmpty(), "runtime dependencies are forbidden: $runtimeDeps")
        assertTrue(Regex("""minSdk\s*=\s*30""").containsMatchIn(gradle))
        assertTrue(Regex("""targetSdk\s*=\s*37""").containsMatchIn(gradle))
        assertTrue(Regex("""compileSdk\s*=\s*37""").containsMatchIn(gradle))
    }
}
