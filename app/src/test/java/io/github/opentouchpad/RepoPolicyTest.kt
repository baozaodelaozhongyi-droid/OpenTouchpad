package io.github.opentouchpad

import java.io.File
import java.util.Properties
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element

/**
 * Executable policy & invariant checks replacing prose rules from AGENTS.md / README.md / XML comments.
 * Runs on every `./gradlew test` and CI build.
 */
class RepoPolicyTest {

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").canonicalFile
        while (dir != null) {
            if (File(dir, "settings.gradle.kts").isFile && File(dir, "app/build.gradle.kts").isFile) {
                return dir
            }
            dir = dir.parentFile
        }
        error("Could not locate OpenTouchpad repository root from ${System.getProperty("user.dir")}")
    }

    private fun parseXml(file: File): Element {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }
        return factory.newDocumentBuilder().parse(file).documentElement
    }

    private fun childElements(parent: Element, tagName: String): List<Element> {
        val nodes = parent.getElementsByTagName(tagName)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun androidAttr(el: Element, name: String): String =
        el.getAttributeNS("http://schemas.android.com/apk/res/android", name)
            .ifEmpty { el.getAttribute("android:$name") }

    @Test
    fun manifestDeclaresNoNetworkOrTrackingPermissions() {
        val manifest = parseXml(File(repoRoot(), "app/src/main/AndroidManifest.xml"))
        val declared = childElements(manifest, "uses-permission")
            .map { androidAttr(it, "name") }
            .toSet()

        val forbidden = setOf(
            "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.ACCESS_WIFI_STATE",
            "android.permission.CHANGE_NETWORK_STATE",
            "android.permission.CHANGE_WIFI_STATE",
            "android.permission.ACCESS_FINE_LOCATION",
            "android.permission.ACCESS_COARSE_LOCATION",
            "com.google.android.gms.permission.AD_ID",
            "android.permission.WAKE_LOCK",
            "android.permission.SCHEDULE_EXACT_ALARM",
            "android.permission.USE_EXACT_ALARM",
        )
        val violations = declared.intersect(forbidden)
        assertTrue(
            "OpenTouchpad must stay offline/zero-telemetry and zero-WakeLock/exact-alarm; forbidden permissions found: $violations",
            violations.isEmpty(),
        )
    }

    @Test
    fun accessibilityServiceConfigPreservesAndroid16ToolContract() {
        val root = parseXml(File(repoRoot(), "app/src/main/res/xml/accessibility_service_config.xml"))
        assertEquals("accessibility-service", root.tagName)
        assertEquals("true", androidAttr(root, "isAccessibilityTool"))
        assertEquals("true", androidAttr(root, "canPerformGestures"))
        assertEquals("true", androidAttr(root, "canRetrieveWindowContent"))
        assertEquals("io.github.opentouchpad.MainActivity", androidAttr(root, "settingsActivity"))

        val flags = androidAttr(root, "accessibilityFlags").split('|').map { it.trim() }.toSet()
        assertTrue(
            "flagRetrieveInteractiveWindows is required for IME auto-minimize detection",
            "flagRetrieveInteractiveWindows" in flags,
        )
        val eventTypes = androidAttr(root, "accessibilityEventTypes").split('|').map { it.trim() }.toSet()
        assertTrue(
            "typeWindowsChanged is required for IME window tracking",
            "typeWindowsChanged" in eventTypes,
        )
    }

    @Test
    fun manifestComponentsAreKeptInProguardAndProperlySecured() {
        val root = repoRoot()
        val manifest = parseXml(File(root, "app/src/main/AndroidManifest.xml"))
        val proguard = File(root, "app/proguard-rules.pro").readText()

        val componentTags = listOf("activity", "service", "receiver")
        val components = componentTags.flatMap { tag ->
            childElements(manifest, tag).map { tag to it }
        }
        assertTrue("Expected manifest components", components.isNotEmpty())

        val seenFqcns = mutableSetOf<String>()
        for ((tag, el) in components) {
            val rawName = androidAttr(el, "name")
            val fqcn = if (rawName.startsWith(".")) "io.github.opentouchpad$rawName" else rawName
            seenFqcns.add(fqcn)
            assertTrue(
                "Manifest <$tag> '$fqcn' must be preserved in app/proguard-rules.pro",
                proguard.contains("-keep class $fqcn"),
            )
            if (fqcn == "io.github.opentouchpad.TouchpadService") {
                assertEquals(
                    "android.permission.BIND_ACCESSIBILITY_SERVICE",
                    androidAttr(el, "permission"),
                )
            }
            if (fqcn == "io.github.opentouchpad.TouchpadActionReceiver") {
                assertEquals("false", androidAttr(el, "exported"))
            }
            if (fqcn == "io.github.opentouchpad.KeepAliveService") {
                assertEquals("false", androidAttr(el, "exported"))
                assertEquals("false", androidAttr(el, "stopWithTask"))
                assertEquals("specialUse", androidAttr(el, "foregroundServiceType"))
            }
            if (fqcn == "io.github.opentouchpad.TouchpadTileService") {
                assertEquals(
                    "android.permission.BIND_QUICK_SETTINGS_TILE",
                    androidAttr(el, "permission"),
                )
                val activeMeta = childElements(el, "meta-data").firstOrNull {
                    androidAttr(it, "name") == "android.service.quicksettings.ACTIVE_TILE"
                }
                assertNotNull("TouchpadTileService must declare ACTIVE_TILE metadata for requestListeningState", activeMeta)
                assertEquals("true", androidAttr(activeMeta!!, "value"))
            }
            if (fqcn == "io.github.opentouchpad.KeepAliveBootReceiver") {
                val actions = childElements(el, "action").map { androidAttr(it, "name") }.toSet()
                assertTrue(
                    "KeepAliveBootReceiver must handle BOOT_COMPLETED",
                    "android.intent.action.BOOT_COMPLETED" in actions,
                )
                assertTrue(
                    "KeepAliveBootReceiver must handle MY_PACKAGE_REPLACED",
                    "android.intent.action.MY_PACKAGE_REPLACED" in actions,
                )
                assertFalse(
                    "KeepAliveBootReceiver must never use LOCKED_BOOT_COMPLETED with credential-encrypted SharedPreferences",
                    "android.intent.action.LOCKED_BOOT_COMPLETED" in actions,
                )
            }
        }
        assertTrue("KeepAliveService must be declared in AndroidManifest.xml", "io.github.opentouchpad.KeepAliveService" in seenFqcns)
        assertTrue("KeepAliveBootReceiver must be declared in AndroidManifest.xml", "io.github.opentouchpad.KeepAliveBootReceiver" in seenFqcns)
        assertTrue("TouchpadTileService must be declared in AndroidManifest.xml", "io.github.opentouchpad.TouchpadTileService" in seenFqcns)
    }

    @Test
    fun englishAndChineseStringResourcesStayInExactParity() {
        val root = repoRoot()
        val enRoot = parseXml(File(root, "app/src/main/res/values/strings.xml"))
        val zhRoot = parseXml(File(root, "app/src/main/res/values-zh-rCN/strings.xml"))

        fun extractStringNames(doc: Element): List<String> =
            childElements(doc, "string").map { it.getAttribute("name") }

        val enNames = extractStringNames(enRoot)
        val zhNames = extractStringNames(zhRoot)
        assertEquals("Duplicate <string> keys in values/strings.xml", enNames.size, enNames.toSet().size)
        assertEquals("Duplicate <string> keys in values-zh-rCN/strings.xml", zhNames.size, zhNames.toSet().size)

        val missingInZh = enNames.toSet() - zhNames.toSet()
        val missingInEn = zhNames.toSet() - enNames.toSet()
        assertTrue("Missing zh-rCN translations: $missingInZh", missingInZh.isEmpty())
        assertTrue("Missing default (EN) translations: $missingInEn", missingInEn.isEmpty())

        fun pluralNames(doc: Element) = childElements(doc, "plurals").map { it.getAttribute("name") }.toSet()
        assertEquals("Missing localized plural resources", pluralNames(enRoot), pluralNames(zhRoot))

        fun extractArraySizes(doc: Element): Map<String, Int> =
            childElements(doc, "string-array").associate { arr ->
                arr.getAttribute("name") to childElements(arr, "item").size
            }

        val enArrays = extractArraySizes(enRoot)
        val zhArrays = extractArraySizes(zhRoot)
        assertEquals("String-array key/size mismatch between EN and zh-rCN", enArrays, zhArrays)
        assertEquals(ButtonLayoutMode.EIGHTEEN.count, enArrays["slot_positions"])
    }

    @Test
    fun gradlePropertiesPreservesCiSafeDefaults() {
        val file = File(repoRoot(), "gradle.properties")
        val raw = file.readText()
        val props = Properties().apply { file.inputStream().use { load(it) } }

        assertEquals("false", props.getProperty("org.gradle.daemon"))
        assertEquals("true", props.getProperty("android.useAndroidX"))
        assertEquals("official", props.getProperty("kotlin.code.style"))
        assertFalse(
            "Do not commit machine-local org.gradle.java.home into gradle.properties",
            props.containsKey("org.gradle.java.home"),
        )
        assertFalse(
            "Do not commit machine-local paths into gradle.properties",
            raw.contains("/home/") || raw.contains("/root/") || raw.contains("/Users/"),
        )

        val jvmArgs = props.getProperty("org.gradle.jvmargs") ?: ""
        val xmxMatch = Regex("""-Xmx(\d+)([mMgG])""").find(jvmArgs)
        assertNotNull("gradle.properties org.gradle.jvmargs must specify -Xmx for CI", xmxMatch)
        val amount = xmxMatch!!.groupValues[1].toInt()
        val unit = xmxMatch.groupValues[2].lowercase()
        val heapMb = if (unit == "g") amount * 1024 else amount
        assertTrue(
            "CI gradle.properties -Xmx must stay >= 1536m (found ${heapMb}m); put low-RAM overrides in ~/.gradle/gradle.properties",
            heapMb >= 1536,
        )
    }

    @Test
    fun releaseVersionMatchesChangelogFile() {
        val root = repoRoot()
        val appGradle = File(root, "app/build.gradle.kts").readText()
        val versionCode = Regex("""versionCode\s*=\s*(\d+)""").find(appGradle)?.groupValues?.get(1)?.toIntOrNull()
        val versionName = Regex("""versionName\s*=\s*"([^"]+)"""").find(appGradle)?.groupValues?.get(1)

        assertNotNull("versionCode must be declared in app/build.gradle.kts", versionCode)
        assertTrue("versionCode must be positive", versionCode!! > 0)
        assertNotNull("versionName must be declared in app/build.gradle.kts", versionName)
        assertTrue(
            "versionName '$versionName' must follow semver X.Y.Z",
            Regex("""^\d+\.\d+\.\d+$""").matches(versionName!!),
        )

        val changelog = File(root, "CHANGELOG/CHANGELOG-v$versionName.md")
        assertTrue(
            "Expected changelog file ${changelog.path} for versionName=$versionName",
            changelog.isFile && changelog.readText().isNotBlank(),
        )
    }

    @Test
    fun scriptsContainNoHardcodedAgentScratchPaths() {
        val scriptsDir = File(repoRoot(), "scripts")
        if (!scriptsDir.isDirectory) return
        val forbiddenPatterns = listOf("/root/.gemini", "/home/antigravity/.gemini", "antigravity-cli/brain")
        for (file in scriptsDir.walkTopDown().filter { it.isFile }) {
            val content = file.readText()
            for (pattern in forbiddenPatterns) {
                assertFalse(
                    "Hardcoded local/agent path '$pattern' found in ${file.relativeTo(repoRoot())}",
                    content.contains(pattern),
                )
            }
        }
    }

    @Test
    fun gradlewBlocksLowMemoryHostBeforeSpawningJvm() {
        val osName = System.getProperty("os.name").orEmpty().lowercase()
        if (osName.contains("win")) return

        val root = repoRoot()
        val gradlew = File(root, "gradlew")
        assertTrue("gradlew wrapper must exist at repo root", gradlew.isFile)
        assertTrue("gradle-wrapper.properties must pin Gradle 9.9.4",
            File(root, "gradle/wrapper/gradle-wrapper.properties").readText().contains("gradle-9.9.4"))

        fun runGuard(extraEnv: Map<String, String>): Pair<Int, String> {
            val pb = ProcessBuilder("sh", gradlew.absolutePath, "--version")
                .directory(root)
                .redirectErrorStream(true)
            pb.environment().putAll(extraEnv)
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().readText()
            assertTrue("gradlew guard timed out", proc.waitFor(10, TimeUnit.SECONDS))
            return proc.exitValue() to out
        }

        val (hostCode, hostOut) = runGuard(
            mapOf(
                "OPENTOUCHPAD_ALLOW_LOW_MEM_GRADLE" to "0",
                "OPENTOUCHPAD_SIMULATE_HOST" to "ser331458405279",
                "OPENTOUCHPAD_SIMULATE_MEM_KB" to "8192000",
            ),
        )
        assertEquals("Blocked host must exit with code 2 before JVM: $hostOut", 2, hostCode)
        assertTrue("Expected guard message, got: $hostOut", hostOut.contains("Refusing to start Gradle JVM"))

        val (memCode, memOut) = runGuard(
            mapOf(
                "OPENTOUCHPAD_ALLOW_LOW_MEM_GRADLE" to "0",
                "OPENTOUCHPAD_SIMULATE_HOST" to "generic-vps",
                "OPENTOUCHPAD_SIMULATE_MEM_KB" to "990000",
            ),
        )
        assertEquals("Low-RAM host (<1.5 GiB) must exit with code 2 before JVM: $memOut", 2, memCode)
        assertTrue("Expected guard message, got: $memOut", memOut.contains("Refusing to start Gradle JVM"))
    }

    @Test
    fun enumsAndButtonModesPreserveTypedContracts() {
        val actionIds = PadAction.entries.map { it.id }
        assertEquals("PadAction ids must be unique", actionIds.size, actionIds.toSet().size)
        for (action in PadAction.entries) {
            assertTrue("PadAction.${action.name}.id must not be blank", action.id.isNotBlank())
            assertEquals(action, PadAction.fromId(action.id))
            assertTrue("PadAction.${action.name}.labelRes must be non-zero", action.labelRes != 0)
            assertTrue("PadAction.${action.name}.iconRes must be non-zero", action.iconRes != 0)
        }

        val dual = PadAction.entries.filter { it.isTwoFinger }
        assertEquals(4, dual.size)
        assertEquals(dual.size, dual.map { it.iconRes }.distinct().size)
        assertEquals(dual.size, dual.map { it.labelRes }.distinct().size)

        val themeIds = ThemeMode.entries.map { it.id }
        assertEquals("ThemeMode ids must be unique", themeIds.size, themeIds.toSet().size)
        for (mode in ThemeMode.entries) {
            assertEquals(mode, ThemeMode.fromId(mode.id))
        }

        assertEquals(ButtonLayoutMode.entries.toList(), ButtonLayoutMode.ALL)
        for (mode in ButtonLayoutMode.entries) {
            assertEquals(mode, ButtonLayoutMode.fromCount(mode.count))
            val defaults = defaultButtonsFor(mode.count)
            assertEquals(mode.count, defaults.size)
            assertTrue("Default layout for $mode must include MOVE_PANEL", PadAction.MOVE_PANEL in defaults)
        }
    }

    private fun extractMethodBody(source: String, signaturePrefix: String): String {
        val start = source.indexOf(signaturePrefix)
        assertTrue("Expected method '$signaturePrefix' in TouchpadService.kt", start >= 0)
        val openBrace = source.indexOf('{', start)
        assertTrue("Expected opening brace for '$signaturePrefix'", openBrace >= 0)
        var depth = 0
        for (i in openBrace until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return source.substring(openBrace + 1, i)
                }
            }
        }
        error("Unclosed brace for '$signaturePrefix'")
    }

    @Test
    fun touchpadServiceResetsAllPointerTrackersInEveryLifecycleHook() {
        val engineSrc = File(
            repoRoot(),
            "app/src/main/java/io/github/opentouchpad/service/TouchpadGestureEngine.kt",
        ).readText()
        val serviceSrc = File(
            repoRoot(),
            "app/src/main/java/io/github/opentouchpad/TouchpadService.kt",
        ).readText()

        val trackerFieldRegex = Regex(
            """private\s+val\s+(\w+)\s*=\s*(?:MutablePointer\w+|SwipeVelocityTracker)\s*\(""",
        )
        val engineTrackerFields = trackerFieldRegex.findAll(engineSrc).map { it.groupValues[1] }.toList()
        assertTrue(
            "Expected pointer/swipe tracker fields in TouchpadGestureEngine.kt",
            engineTrackerFields.size >= 2,
        )
        val serviceTrackerFields = trackerFieldRegex.findAll(serviceSrc).map { it.groupValues[1] }.toList()
        assertTrue(
            "Pointer/swipe tracker fields must live in TouchpadGestureEngine.kt, not TouchpadService.kt; found: $serviceTrackerFields",
            serviceTrackerFields.isEmpty(),
        )

        val engineResetBody = extractMethodBody(engineSrc, "fun resetPointerTrackers()")
        for (field in engineTrackerFields) {
            assertTrue(
                "Tracker field '$field' must be reset inside TouchpadGestureEngine.resetPointerTrackers()",
                engineResetBody.contains("$field.reset()"),
            )
        }

        val engineLifecycleResetMethods = listOf(
            "onScreenOff",
            "onInterrupt",
            "onPanelRemoved",
            "cancelTouchState",
        )
        for (method in engineLifecycleResetMethods) {
            val body = extractMethodBody(engineSrc, "fun $method()")
            assertTrue(
                "TouchpadGestureEngine.$method() must call resetPointerTrackers()",
                body.contains("resetPointerTrackers()"),
            )
        }

        val allowedResetCalls = listOf("touchpadGesture.resetPointerTrackers()") +
            engineLifecycleResetMethods.map { "touchpadGesture.$it()" }

        val requiredHooks = listOf(
            "private fun cleanupService()",
            "private fun onScreenTurnedOff()",
            "override fun onInterrupt()",
            "private fun removePanel(",
            "private fun cancelPadTouchState()",
        )
        for (hook in requiredHooks) {
            val body = extractMethodBody(serviceSrc, hook)
            assertTrue(
                "Lifecycle hook '$hook' must call touchpadGesture.resetPointerTrackers() or a verified lifecycle reset method ($allowedResetCalls)",
                allowedResetCalls.any { body.contains(it) },
            )
        }
    }

    @Test
    fun docsStayPrunedAndFreeOfStaleClaims() {
        val root = repoRoot()
        val agents = File(root, "AGENTS.md")
        assertTrue("Root AGENTS.md must exist", agents.isFile)
        val agentsText = agents.readText()
        assertTrue(
            "AGENTS.md must stay concise (<= 600 bytes, got ${agents.length()} bytes); put enforceable rules in code/tests/CI",
            agents.length() <= 600L,
        )
        assertFalse(
            "AGENTS.md must not hardcode transient model IDs",
            Regex("""gemini-\d|claude-(?:opus|sonnet)-\d""").containsMatchIn(agentsText),
        )

        val readme = File(root, "README.md")
        if (readme.isFile) {
            val readmeText = readme.readText()
            val removedNames = File(root, "app/src/test/resources/removed-feature-names.txt").readLines()
            assertTrue(removedNames.size >= 2)
            for (name in removedNames) {
                assertFalse("README.md must not reference removed $name feature", readmeText.contains(name, ignoreCase = true))
            }
            assertFalse(
                "README.md must not claim stale 180dp minimum width (real PANEL_MIN_WIDTH_DP=$PANEL_MIN_WIDTH_DP)",
                readmeText.contains("180dp"),
            )
            assertFalse(
                "README.md build instructions must use ./gradlew wrapper rather than bare 'gradle --no-daemon'",
                Regex("""(?<![./])gradle\s+--no-daemon""").containsMatchIn(readmeText),
            )
        }
    }

    @Test
    fun allVisibleAccessibilityOverlayWindowsEnableHardwareAcceleration() {
        val root = repoRoot()
        val srcRoot = File(root, "app/src/main/java/io/github/opentouchpad")
        val ktFiles = srcRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }.toList()
        assertTrue("Expected Kotlin sources under ${srcRoot.path}", ktFiles.isNotEmpty())

        val marker = "WindowManager.LayoutParams("
        var accessibilityOverlayCount = 0
        var applicationOverlayCount = 0
        for (file in ktFiles) {
            val src = file.readText()
            val relPath = file.relativeTo(root).path
            var searchFrom = 0
            while (true) {
                val idx = src.indexOf(marker, searchFrom)
                if (idx < 0) break
                var depth = 0
                var end = idx + marker.length - 1
                for (i in (idx + marker.length - 1) until src.length) {
                    when (src[i]) {
                        '(' -> depth++
                        ')' -> {
                            depth--
                            if (depth == 0) {
                                end = i + 1
                                break
                            }
                        }
                    }
                }
                val call = src.substring(idx, end)
                if (call.contains("TYPE_ACCESSIBILITY_OVERLAY")) {
                    accessibilityOverlayCount++
                    assertTrue(
                        "Every visible TYPE_ACCESSIBILITY_OVERLAY window must set FLAG_HARDWARE_ACCELERATED to avoid CPU software rendering ($relPath):\n$call",
                        call.contains("FLAG_HARDWARE_ACCELERATED"),
                    )
                } else if (call.contains("TYPE_APPLICATION_OVERLAY")) {
                    applicationOverlayCount++
                    assertFalse(
                        "0x0 invisible TYPE_APPLICATION_OVERLAY guard window must omit FLAG_HARDWARE_ACCELERATED to allocate zero GPU surface ($relPath):\n$call",
                        call.contains("FLAG_HARDWARE_ACCELERATED"),
                    )
                }
                searchFrom = end
            }
        }
        assertTrue(
            "Expected at least 7 TYPE_ACCESSIBILITY_OVERLAY windows across app sources, found $accessibilityOverlayCount",
            accessibilityOverlayCount >= 7,
        )
        assertTrue(
            "Expected 0x0 rotationGuardView TYPE_APPLICATION_OVERLAY window across app sources",
            applicationOverlayCount >= 1,
        )
    }

    @Test
    fun refreshPanelScreenLocationAlwaysReadsFreshWindowCoords() {
        val src = File(repoRoot(), "app/src/main/java/io/github/opentouchpad/TouchpadService.kt").readText()
        val body = extractMethodBody(src, "private fun refreshPanelScreenLocation(")
        assertTrue(
            "refreshPanelScreenLocation() must call getLocationOnScreen(panelLocationOnScreen)",
            body.contains("getLocationOnScreen(panelLocationOnScreen)"),
        )
        assertFalse(
            "refreshPanelScreenLocation() must never cache getLocationOnScreen behind a dirty/isLaidOut flag (WMS relayout and scale transitions invalidate cached coords asynchronously)",
            body.contains("panelLocationDirty") || body.contains("isLaidOut"),
        )
    }

    private fun stripKotlinComments(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        val n = source.length
        while (i < n) {
            val c = source[i]
            val next = if (i + 1 < n) source[i + 1] else '\u0000'
            when {
                // Triple-quoted raw string literal
                c == '"' && i + 2 < n && source[i + 1] == '"' && source[i + 2] == '"' -> {
                    out.append("\"\"\"")
                    i += 3
                    while (i < n) {
                        if (source[i] == '"' && i + 2 < n && source[i + 1] == '"' && source[i + 2] == '"') {
                            out.append("\"\"\"")
                            i += 3
                            break
                        }
                        out.append(source[i++])
                    }
                }
                // Standard string literal
                c == '"' -> {
                    out.append(c)
                    i++
                    while (i < n) {
                        val sc = source[i++]
                        out.append(sc)
                        if (sc == '\\' && i < n) {
                            out.append(source[i++])
                        } else if (sc == '"') {
                            break
                        }
                    }
                }
                // Char literal
                c == '\'' -> {
                    out.append(c)
                    i++
                    while (i < n) {
                        val cc = source[i++]
                        out.append(cc)
                        if (cc == '\\' && i < n) {
                            out.append(source[i++])
                        } else if (cc == '\'') {
                            break
                        }
                    }
                }
                // Line comment
                c == '/' && next == '/' -> {
                    i += 2
                    while (i < n && source[i] != '\n') i++
                }
                // Block comment (supports Kotlin nesting)
                c == '/' && next == '*' -> {
                    i += 2
                    var depth = 1
                    while (i < n && depth > 0) {
                        if (source[i] == '/' && i + 1 < n && source[i + 1] == '*') {
                            depth++
                            i += 2
                        } else if (source[i] == '*' && i + 1 < n && source[i + 1] == '/') {
                            depth--
                            i += 2
                        } else {
                            i++
                        }
                    }
                    out.append(' ')
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    @Test
    fun serviceModulesDoNotReferenceTouchpadServiceConcreteClass() {
        val root = repoRoot()
        val serviceDir = File(root, "app/src/main/java/io/github/opentouchpad/service")
        assertTrue("Expected service modules directory at ${serviceDir.path}", serviceDir.isDirectory)
        val ktFiles = serviceDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .toList()
        assertTrue("Expected Kotlin files under ${serviceDir.path}", ktFiles.isNotEmpty())

        val forbidden = Regex("""\bTouchpadService\b""")
        val violations = mutableListOf<String>()
        for (file in ktFiles) {
            val stripped = stripKotlinComments(file.readText())
            if (forbidden.containsMatchIn(stripped)) {
                violations += file.relativeTo(root).path
            }
        }
        assertTrue(
            "Service modules must follow strict layered DAG and never reference concrete TouchpadService; violations: $violations",
            violations.isEmpty(),
        )
    }

    @Test
    fun settingsModulesDoNotReferenceConcreteActivityOrTouchpadService() {
        val root = repoRoot()
        val settingsDir = File(root, "app/src/main/java/io/github/opentouchpad/settings")
        assertTrue("Expected settings modules directory at ${settingsDir.path}", settingsDir.isDirectory)
        val ktFiles = settingsDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .toList()
        assertTrue("Expected Kotlin files under ${settingsDir.path}", ktFiles.isNotEmpty())

        val forbidden = Regex("""\b(MainActivity|TouchpadService)\b""")
        val violations = mutableListOf<String>()
        for (file in ktFiles) {
            val stripped = stripKotlinComments(file.readText())
            if (forbidden.containsMatchIn(stripped)) {
                violations += file.relativeTo(root).path
            }
        }
        assertTrue(
            "Settings modules must follow strict layered DAG and never reference concrete MainActivity or TouchpadService; violations: $violations",
            violations.isEmpty(),
        )
    }

    @Test
    fun appBuildGradleHasZeroRuntimeDependencies() {
        val gradleFile = File(repoRoot(), "app/build.gradle.kts")
        val stripped = stripKotlinComments(gradleFile.readText())
        val runtimeDepRegex = Regex("""\b(?:implementation|api|runtimeOnly|compileOnly)\s*\(""")
        val matches = runtimeDepRegex.findAll(stripped).map { it.value }.toList()
        assertTrue(
            "Release APK must stay zero-dependency pure Android SDK (only testImplementation/androidTestImplementation allowed); found: $matches",
            matches.isEmpty(),
        )
    }

    @Test
    fun pureStateEnginesHaveZeroAndroidImports() {
        val root = repoRoot()
        val pureEngineFiles = listOf(
            "app/src/main/java/io/github/opentouchpad/TwoFingerMotion.kt",
            "app/src/main/java/io/github/opentouchpad/service/TwoFingerSession.kt",
            "app/src/main/java/io/github/opentouchpad/PadAction.kt",
            "app/src/main/java/io/github/opentouchpad/ButtonSlots.kt",
            "app/src/main/java/io/github/opentouchpad/ConfigBackupCodec.kt",
            "app/src/main/java/io/github/opentouchpad/PrefsTypeSanitizer.kt",
            "app/src/main/java/io/github/opentouchpad/service/GestureQueueEngine.kt",
            "app/src/main/java/io/github/opentouchpad/service/FloatingBallGestureEngine.kt",
            "app/src/main/java/io/github/opentouchpad/service/RadialMenuStateEngine.kt",
            "app/src/main/java/io/github/opentouchpad/service/TouchpadGestureEngine.kt",
            "app/src/main/java/io/github/opentouchpad/service/OverlayWindowRecoveryEngine.kt",
            "app/src/main/java/io/github/opentouchpad/service/ActionButtonInteractionEngine.kt",
            "app/src/main/java/io/github/opentouchpad/service/DisplayStateSyncEngine.kt",
            "app/src/main/java/io/github/opentouchpad/service/ShortcutDrawingEngine.kt",
            "app/src/main/java/io/github/opentouchpad/service/ButtonPageController.kt",
            "app/src/main/java/io/github/opentouchpad/service/KeyboardMinimizeController.kt",
            "app/src/main/java/io/github/opentouchpad/OfflineVoiceController.kt",
            "app/src/main/java/io/github/opentouchpad/TargetScanCoordinator.kt",
            "app/src/main/java/io/github/opentouchpad/DwellEdgeController.kt",
            "app/src/main/java/io/github/opentouchpad/AssistSnapMath.kt",
            "app/src/main/java/io/github/opentouchpad/AssistSnapOcclusion.kt",
            "app/src/main/java/io/github/opentouchpad/AssistSnapCandidateFilter.kt",
            "app/src/main/java/io/github/opentouchpad/AssistSnapStrategyEngine.kt",
            "app/src/main/java/io/github/opentouchpad/settings/ButtonSlotEditorState.kt",
        )
        val androidImportRegex = Regex("""^\s*import\s+android\.""", RegexOption.MULTILINE)
        val resourceRegex = Regex("""\bR\.|\.(labelRes|iconRes)\b""")
        val violations = mutableListOf<String>()
        for (relPath in pureEngineFiles) {
            val file = File(root, relPath)
            assertTrue("Expected pure state engine file at $relPath", file.isFile)
            val stripped = stripKotlinComments(file.readText())
            if (androidImportRegex.containsMatchIn(stripped) || resourceRegex.containsMatchIn(stripped)) {
                violations += relPath
            }
        }
        assertTrue(
            "Pure engines and action definitions must avoid Android imports and resources; violations: $violations",
            violations.isEmpty(),
        )
    }

    @Test
    fun kotlinSourcesContainNoHardcodedCjkStrings() {
        val root = repoRoot()
        val srcDir = File(root, "app/src")
        assertTrue("Expected Kotlin sources directory at ${srcDir.path}", srcDir.isDirectory)
        val ktFiles = srcDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .toList()
        assertTrue("Expected Kotlin source files under ${srcDir.path}", ktFiles.isNotEmpty())

        val cjkRegex = Regex("""[\u4E00-\u9FFF]""")
        val violations = mutableListOf<String>()
        for (file in ktFiles) {
            val stripped = stripKotlinComments(file.readText())
            stripped.lineSequence().forEachIndexed { idx, line ->
                if (cjkRegex.containsMatchIn(line)) {
                    violations += "${file.relativeTo(root).path}:${idx + 1}: ${line.trim()}"
                }
            }
        }
        assertTrue(
            "All user-facing strings must be localized in strings.xml; hardcoded CJK found outside comments:\n${violations.joinToString("\n")}",
            violations.isEmpty(),
        )
    }

    @Test
    fun platformHygieneEnforcesBackupRulesPredictiveBackAndReproducibleBuilds() {
        val root = repoRoot()
        val gradleStripped = stripKotlinComments(File(root, "app/build.gradle.kts").readText())
        assertTrue(
            "app/build.gradle.kts must declare dependenciesInfo block for F-Droid reproducible builds",
            Regex("""dependenciesInfo\s*\{[^}]*includeInApk\s*=\s*false[^}]*includeInBundle\s*=\s*false""", RegexOption.DOT_MATCHES_ALL)
                .containsMatchIn(gradleStripped),
        )

        val manifest = parseXml(File(root, "app/src/main/AndroidManifest.xml"))
        val appEl = childElements(manifest, "application").single()
        assertEquals("@xml/backup_rules", androidAttr(appEl, "fullBackupContent"))
        assertEquals("@xml/data_extraction_rules", androidAttr(appEl, "dataExtractionRules"))
        assertEquals("true", androidAttr(appEl, "enableOnBackInvokedCallback"))

        val backupRules = parseXml(File(root, "app/src/main/res/xml/backup_rules.xml"))
        assertEquals("full-backup-content", backupRules.tagName)
        val backupIncludes = childElements(backupRules, "include")
            .map { it.getAttribute("domain") to it.getAttribute("path") }
            .toSet()
        assertEquals(
            "backup_rules.xml must allowlist only opentouchpad.xml and assist-gestures (never wildcard filesDir)",
            setOf("sharedpref" to "opentouchpad.xml", "file" to "assist-gestures"),
            backupIncludes,
        )

        val extractionRules = parseXml(File(root, "app/src/main/res/xml/data_extraction_rules.xml"))
        assertEquals("data-extraction-rules", extractionRules.tagName)
        for (sectionTag in listOf("cloud-backup", "device-transfer")) {
            val section = childElements(extractionRules, sectionTag).single()
            val includes = childElements(section, "include")
                .map { it.getAttribute("domain") to it.getAttribute("path") }
                .toSet()
            assertEquals(
                "data_extraction_rules.xml <$sectionTag> must allowlist only opentouchpad.xml and assist-gestures",
                setOf("sharedpref" to "opentouchpad.xml", "file" to "assist-gestures"),
                includes,
            )
        }
    }

    @Test
    fun ciQualityGatesEnforceCoverageLintAndReleaseChecksums() {
        val root = repoRoot()
        val gradleStripped = stripKotlinComments(File(root, "app/build.gradle.kts").readText())
        assertTrue(
            "app/build.gradle.kts must configure Kover verification with minBound",
            Regex("""minBound\s*\(\s*\d+\s*\)""").containsMatchIn(gradleStripped),
        )
        assertTrue(
            "app/build.gradle.kts must configure Android Lint with abortOnError = true",
            Regex("""abortOnError\s*=\s*true""").containsMatchIn(gradleStripped),
        )

        val buildYml = File(root, ".github/workflows/build.yml").readText()
        assertTrue("build.yml must run koverVerify", buildYml.contains("koverVerify"))
        assertTrue("build.yml must run lintDebug", buildYml.contains("lintDebug"))

        val releaseYml = File(root, ".github/workflows/release.yml").readText()
        assertTrue("release.yml must run koverVerify", releaseYml.contains("koverVerify"))
        assertTrue("release.yml must run lintDebug", releaseYml.contains("lintDebug"))
        assertTrue("release.yml must generate .sha256 release checksum", releaseYml.contains(".sha256") && releaseYml.contains("sha256sum"))
        assertTrue("release.yml must run actions/attest-build-provenance", releaseYml.contains("actions/attest-build-provenance"))
        assertTrue(
            "release.yml must grant id-token: write and attestations: write for SLSA provenance",
            releaseYml.contains("id-token: write") && releaseYml.contains("attestations: write"),
        )
        assertTrue("build.yml must validate gradle wrapper", buildYml.contains("gradle/actions/wrapper-validation"))
        assertTrue("release.yml must validate gradle wrapper", releaseYml.contains("gradle/actions/wrapper-validation"))
    }

    @Test
    fun supplyChainAndWorkflowSecurityPoliciesHold() {
        val root = repoRoot()

        val wrapperProps = File(root, "gradle/wrapper/gradle-wrapper.properties").readText()
        assertTrue(
            "gradle-wrapper.properties must pin a 64-hex distributionSha256Sum",
            Regex("""^distributionSha256Sum=[0-9a-f]{64}$""", RegexOption.MULTILINE).containsMatchIn(wrapperProps),
        )

        for (doc in listOf("PRIVACY.md", "SECURITY.md")) {
            val file = File(root, doc)
            assertTrue("Expected root $doc to exist and be non-empty", file.isFile && file.readText().isNotBlank())
        }

        val workflowsDir = File(root, ".github/workflows")
        val workflowFiles = workflowsDir.listFiles { f -> f.isFile && (f.extension == "yml" || f.extension == "yaml") }
            ?.sortedBy { it.name }
            .orEmpty()
        assertTrue("Expected workflow files in .github/workflows", workflowFiles.size >= 3)
        val topLevelReadPerms = Regex("""^permissions:\s*\r?\n\s+contents:\s*read\b""", RegexOption.MULTILINE)
        for (wf in workflowFiles) {
            val text = wf.readText()
            assertTrue(
                "${wf.name} must declare least-privilege top-level `permissions: contents: read`",
                topLevelReadPerms.containsMatchIn(text),
            )
        }
    }

    @Test
    fun actionButtonsUseStandardOnClickListenerAndTouchUpOnlyPerformsClick() {
        val root = repoRoot()
        val serviceSrc = File(root, "app/src/main/java/io/github/opentouchpad/TouchpadService.kt").readText()
        val attachBody = extractMethodBody(serviceSrc, "private fun attachActionButtonBehavior(")
        assertTrue(
            "Normal action buttons must register standard button.setOnClickListener",
            attachBody.contains("button.setOnClickListener"),
        )
        assertTrue(
            "Touch up path must invoke button.performClick()",
            attachBody.contains("button.performClick()"),
        )
        val retireBody = extractMethodBody(serviceSrc, "private fun retireActionButtonViewState(")
        assertTrue(
            "Retiring buttons must detach OnTouchListener and OnClickListener",
            retireBody.contains("view.setOnTouchListener(null)") && retireBody.contains("view.setOnClickListener(null)"),
        )

        val engineSrc = File(root, "app/src/main/java/io/github/opentouchpad/service/ActionButtonInteractionEngine.kt").readText()
        val touchUpBody = extractMethodBody(engineSrc, "fun onTouchUp(")
        assertTrue("onTouchUp must delegate to host.onPerformClick()", touchUpBody.contains("host.onPerformClick()"))
        assertFalse(
            "onTouchUp must never execute business action directly (must go through standard OnClickListener)",
            touchUpBody.contains("onExecuteClickAction"),
        )
    }

    @Test
    fun releaseWorkflowChecksOutExistingInputTagAndVerifiesHeadCommit() {
        val releaseYml = File(repoRoot(), ".github/workflows/release.yml").readText()
        assertTrue("release.yml must keep push tags trigger", releaseYml.contains("tags:") && releaseYml.contains("- 'v*'"))
        assertTrue("release.yml must keep workflow_dispatch tag input", releaseYml.contains("workflow_dispatch:") && releaseYml.contains("tag:"))
        assertTrue(
            "release.yml checkout must target refs/tags/<inputs.tag> on workflow_dispatch and github.ref on tag push",
            releaseYml.contains("github.event_name == 'workflow_dispatch' && format('refs/tags/{0}', inputs.tag) || github.ref"),
        )
        assertTrue(
            "release.yml must verify tag existence and dereference tag to commit",
            releaseYml.contains("refs/tags/\${TAG}") && releaseYml.contains("refs/tags/\${TAG}^{commit}"),
        )
        assertTrue(
            "release.yml must verify checked out HEAD matches tag commit",
            releaseYml.contains("git rev-parse --verify HEAD") && releaseYml.contains("\"\$HEAD_COMMIT\" != \"\$TAG_COMMIT\""),
        )
        assertTrue(
            "release.yml must reject manual workflow_dispatch when trigger ref does not match inputs.tag",
            releaseYml.contains("\"\$GITHUB_REF\" != \"refs/tags/\${INPUT_TAG}\""),
        )
        assertTrue(
            "release.yml must verify dereferenced GITHUB_SHA matches tag commit",
            releaseYml.contains("EVENT_COMMIT=\$(git rev-parse --verify \"\${GITHUB_SHA}^{commit}\"") &&
                releaseYml.contains("\"\$EVENT_COMMIT\" != \"\$TAG_COMMIT\""),
        )
        val verifyIdx = releaseYml.indexOf("\n  verify:\n")
        val releaseJobIdx = releaseYml.indexOf("\n  release:\n")
        assertTrue("release.yml must separate verify and release jobs", verifyIdx > 0 && releaseJobIdx > verifyIdx)
        val verifyBlock = releaseYml.substring(verifyIdx, releaseJobIdx)
        val releaseBlock = releaseYml.substring(releaseJobIdx)
        assertFalse("release.yml verify job must never access signing secrets", verifyBlock.contains("secrets."))
        assertTrue("release.yml verify job must run tests, koverVerify, and lintDebug", verifyBlock.contains("./gradlew --no-daemon test koverVerify lintDebug"))
        assertTrue("release.yml release job must depend on verify and run only assembleRelease", releaseBlock.contains("needs: verify") && releaseBlock.contains("./gradlew --no-daemon assembleRelease"))
        assertTrue(
            "release.yml must preserve versionName and CHANGELOG checks",
            releaseYml.contains("versionName") && releaseYml.contains("CHANGELOG/CHANGELOG-\${TAG}.md"),
        )
    }

    @Test
    fun buildWorkflowIsolatesReleaseSigningSecretsAndSmokeGmdVerifiesMatrixCompleteness() {
        val root = repoRoot()
        val buildYml = File(root, ".github/workflows/build.yml").readText()
        val apkIdx = buildYml.indexOf("\n  apk:\n")
        val apkDevIdx = buildYml.indexOf("\n  apk-dev:\n")
        val smokeIdx = buildYml.indexOf("\n  release-apk-smoke:\n")
        assertTrue("Expected apk, apk-dev, and release-apk-smoke jobs in build.yml", apkIdx > 0 && apkDevIdx > apkIdx && smokeIdx > apkDevIdx)
        val apkBlock = buildYml.substring(apkIdx, apkDevIdx)
        val apkDevBlock = buildYml.substring(apkDevIdx, smokeIdx)
        assertTrue(
            "Production Release APK job must be strictly gated on trusted main/master pushes",
            apkBlock.contains("github.event_name == 'push' && (github.ref == 'refs/heads/main' || github.ref == 'refs/heads/master')"),
        )
        assertFalse(
            "Dev Release APK job must never access repository secrets",
            apkDevBlock.contains("secrets."),
        )
        assertTrue(
            "Dev Release APK job must clearly label ephemeral CI signing",
            apkDevBlock.contains("app-release-ci-signed.apk") && apkDevBlock.contains("ephemeral-dev-ci"),
        )

        val gmdYml = File(root, ".github/workflows/smoke-gmd.yml").readText()
        assertTrue(
            "merged-coverage must inspect needs results JSON and verify enabled matrix artifacts",
            gmdYml.contains("NEEDS_JSON: \${{ toJSON(needs) }}") &&
                gmdYml.contains("Enabled Matrix Completeness Gate"),
        )
    }

    @Test
    fun interruptMustKeepPanelTimersAndCancelAllButtonPresses() {
        val src = File(repoRoot(), "app/src/main/java/io/github/opentouchpad/TouchpadService.kt").readText()
        val body = extractMethodBody(stripKotlinComments(src), "override fun onInterrupt()")
        assertFalse(body.contains("removeCallbacksAndMessages(null)"))
        assertFalse(body.contains("cancelPageAutoReturn()"))
        assertTrue(body.contains("activePresses.cancelAll()"))
    }

    @Test
    fun floatingBallScreenOffOrientationGuardsStayIntact() {
        val root = repoRoot()

        val serviceSrc = stripKotlinComments(
            File(root, "app/src/main/java/io/github/opentouchpad/TouchpadService.kt").readText(),
        )
        val configChangedBody = extractMethodBody(serviceSrc, "override fun onConfigurationChanged(")
        assertTrue(
            "TouchpadService.onConfigurationChanged must delegate through displayStateSync.onConfigurationChanged",
            configChangedBody.contains("displayStateSync.onConfigurationChanged("),
        )
        assertFalse(
            "TouchpadService.onConfigurationChanged must not bypass screen-off guard with direct buildPanel/rebuildPanelForRotation calls",
            configChangedBody.contains("buildPanel(") || configChangedBody.contains("rebuildPanelForRotation("),
        )
        val refreshBody = extractMethodBody(serviceSrc, "private fun refreshScreenMetrics(")
        assertTrue(
            "refreshScreenMetrics must consult live DisplayManager via resolveServiceDisplay() and resolveDisplayMetrics()",
            refreshBody.contains("resolveServiceDisplay()") && refreshBody.contains("resolveDisplayMetrics("),
        )

        val syncEngineSrc = stripKotlinComments(
            File(root, "app/src/main/java/io/github/opentouchpad/service/DisplayStateSyncEngine.kt").readText(),
        )
        val engineConfigBody = extractMethodBody(syncEngineSrc, "fun onConfigurationChanged(")
        val screenOffGuardIdx = engineConfigBody.indexOf("if (host.isScreenOff)")
        val refreshIdx = engineConfigBody.indexOf("refreshWithNewConfig()")
        assertTrue(
            "DisplayStateSyncEngine.onConfigurationChanged must short-circuit when screen is off before rebuilding",
            screenOffGuardIdx in 0 until refreshIdx,
        )

        val ballSrc = stripKotlinComments(
            File(root, "app/src/main/java/io/github/opentouchpad/service/FloatingBallController.kt").readText(),
        )
        val attachBody = extractMethodBody(ballSrc, "fun attachMiniDot(")
        assertFalse(
            "FloatingBallController.attachMiniDot must not persist transient bounds via keepInBounds() or setBallPos()",
            attachBody.contains("keepInBounds(") || attachBody.contains("setBallPos("),
        )

        val powerSrc = stripKotlinComments(
            File(root, "app/src/main/java/io/github/opentouchpad/service/PowerThermalController.kt").readText(),
        )
        assertTrue(
            "PowerThermalController must register ACTION_SCREEN_OFF, ACTION_SCREEN_ON, and ACTION_USER_PRESENT",
            powerSrc.contains("Intent.ACTION_SCREEN_OFF") &&
                powerSrc.contains("Intent.ACTION_SCREEN_ON") &&
                powerSrc.contains("Intent.ACTION_USER_PRESENT"),
        )
    }

    @Test
    fun settingsCardsUseDistinctValidVectorIcons() {
        val root = repoRoot()
        val mainDir = File(root, "app/src/main/java/io/github/opentouchpad")
        val drawableDir = File(root, "app/src/main/res/drawable")
        val cardCallRegex = Regex(
            """collapsibleCard\s*\([\s\S]{0,400}?cardId\s*=\s*"([^"]+)"[\s\S]{0,300}?iconResId\s*=\s*R\.drawable\.([a-z0-9_]+)""",
        )

        val iconsByCard = linkedMapOf<String, String>()
        mainDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.path }
            .forEach { file ->
                val stripped = stripKotlinComments(file.readText())
                cardCallRegex.findAll(stripped).forEach { match ->
                    val cardId = match.groupValues[1]
                    val iconName = match.groupValues[2]
                    val prev = iconsByCard.put(cardId, iconName)
                    assertTrue("Duplicate settings cardId '$cardId'", prev == null)
                }
            }

        assertEquals(
            setOf(
                "appearance",
                "pad",
                "buttons",
                "ball",
                "ball_gestures",
                "cursor",
                "accessibility_assist",
                "keep_alive",
                "about",
            ),
            iconsByCard.keys,
        )

        val cardsByIcon = iconsByCard.entries.groupBy({ it.value }, { it.key })
        val duplicates = cardsByIcon.filterValues { it.size > 1 }
        assertTrue(
            "Settings cards must not share header icons: $duplicates",
            duplicates.isEmpty(),
        )

        for ((cardId, iconName) in iconsByCard) {
            val xmlFile = File(drawableDir, "$iconName.xml")
            assertTrue("Missing vector drawable ${xmlFile.path} for card '$cardId'", xmlFile.isFile)
            val vector = parseXml(xmlFile)
            assertEquals("Expected <vector> root in ${xmlFile.name}", "vector", vector.tagName)
            assertTrue(
                "Expected at least one <path> in ${xmlFile.name}",
                childElements(vector, "path").isNotEmpty(),
            )
        }
    }
}
