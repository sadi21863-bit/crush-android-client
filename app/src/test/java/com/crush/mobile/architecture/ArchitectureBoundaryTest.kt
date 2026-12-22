package com.crush.mobile.architecture

import com.crush.mobile.data.crush.EngineConfigInjector
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Static boundary ratchet for the APP -> CHAT / CODE -> CORE architecture.
 *
 * These tests read the MAIN source set only. They are intentionally simple
 * import/text scans: the compiler already proves the graph builds, while this
 * suite proves the DIRECTION cannot silently regress when a new file is added.
 * Wildcard and aliased `com.crush.mobile` imports are included in the scan, so
 * neither can evade the allow-lists.
 *
 * Layer map (see docs/architecture/CORE-CHAT-CODE.md):
 *  - CORE: core, data, domain, engine, execution, project, util,
 *          ui.components, ui.theme, ui.blocks
 *  - CHAT: feature.chat + ui.screens.chat
 *  - CODE: feature.code
 *  - APP:  everything else (MainActivity, CrushMobileApp, di, service,
 *          ui.navigation, ui root helpers, onboarding/settings/diagnostics)
 */
class ArchitectureBoundaryTest {

    private data class Source(val path: String, val text: String)

    private fun mainRoot(): File {
        var dir: File? = File(System.getProperty("user.dir").orEmpty()).absoluteFile
        while (dir != null) {
            val fromModule = File(dir, "src/main/java/com/crush/mobile")
            if (fromModule.isDirectory) return fromModule
            val fromRoot = File(dir, "app/src/main/java/com/crush/mobile")
            if (fromRoot.isDirectory) return fromRoot
            dir = dir.parentFile
        }
        error("app/src/main/java/com/crush/mobile not found above ${System.getProperty("user.dir")}")
    }

    private fun sources(vararg packagePaths: String): List<Source> {
        val root = mainRoot()
        return packagePaths.flatMap { rel ->
            val dir = File(root, rel)
            assertTrue("source directory missing: $rel", dir.isDirectory)
            dir.walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .map { file ->
                    Source(
                        path = file.relativeTo(root).invariantSeparatorsPath,
                        text = file.readText(),
                    )
                }
                .toList()
        }
    }

    private fun crushImports(source: Source): List<String> =
        Regex(
            """^import\s+(com\.crush\.mobile\.[A-Za-z0-9_.*]+)(?:\s+as\s+\w+)?$""",
            RegexOption.MULTILINE,
        )
            .findAll(source.text)
            .map { it.groupValues[1] }
            .toList()

    private fun assertOnlyImportsFrom(
        label: String,
        sources: List<Source>,
        allowedRoots: Set<String>,
    ) {
        val allowedPrefixes = allowedRoots.map { "com.crush.mobile.$it" } + "com.crush.mobile.R"
        val violations = sources.flatMap { source ->
            crushImports(source)
                .filterNot { imported ->
                    allowedPrefixes.any { prefix ->
                        imported == prefix || imported.startsWith("$prefix.")
                    }
                }
                .map { "${source.path} -> $it" }
        }
        assertTrue(
            "$label has forbidden imports:\n" + violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    private fun coreSources() = sources(
        "core", "data", "domain", "engine", "execution", "project", "util",
        "ui/components", "ui/theme", "ui/blocks",
    )

    private fun chatSources() = sources("feature/chat", "ui/screens/chat")

    private fun codeSources() = sources("feature/code")

    @Test
    fun `core never imports app or feature layers`() {
        assertOnlyImportsFrom(
            label = "CORE",
            sources = coreSources(),
            allowedRoots = setOf(
                "core", "data", "domain", "engine", "execution", "project", "util",
                "ui.components", "ui.theme", "ui.blocks",
            ),
        )
    }

    @Test
    fun `chat depends only on core and chat`() {
        assertOnlyImportsFrom(
            label = "CHAT",
            sources = chatSources(),
            allowedRoots = setOf(
                "core", "data", "domain", "engine", "execution", "project", "util",
                "ui.components", "ui.theme", "ui.blocks",
                "feature.chat", "ui.screens.chat",
            ),
        )
    }

    @Test
    fun `code depends only on core and code`() {
        assertOnlyImportsFrom(
            label = "CODE",
            sources = codeSources(),
            allowedRoots = setOf(
                "core", "data", "domain", "engine", "execution", "project", "util",
                "ui.components", "ui.theme", "ui.blocks",
                "feature.code",
            ),
        )
    }

    @Test
    fun `chat and code never construct process execution authorities`() {
        val constructors = listOf(
            "RunLeaseRegistry(",
            "ExecutionController(",
            "ExecutionEventAdapter(",
            "ExecutionStore(",
            "ExecutionReconciler(",
            "BackgroundRunKeeper(",
            "ConfirmedEventBuffer(",
            "CrushEngine(",
            "RoomProjectStore(",
            "ProjectTrustService(",
            "ReviewHistory(",
        )
        val violations = (chatSources() + codeSources()).flatMap { source ->
            constructors.filter { it in source.text }.map { "${source.path} constructs $it" }
        }
        assertTrue(
            "features must receive execution authorities from the APP composition root:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    @Test
    fun `chat conversation-only policy stays deny-all and code never inherits it`() {
        // Engine-boundary half: every coding tool stays on the chat deny list.
        val denied = EngineConfigInjector.CHAT_DISABLED_TOOLS
        listOf(
            "bash", "edit", "multiedit", "write", "view", "agent",
            "agent_dispatch", "question", "todos",
        ).forEach { tool ->
            assertTrue("chat deny list lost '$tool'", tool in denied)
        }

        // The spawn gate is chat-keyed, not feature-keyed: legacy ("") and the
        // dedicated chat pool only. Project engines are deliberately untouched.
        val engineSource = sources("engine").single { it.path.endsWith("CrushEngine.kt") }
        assertTrue(
            "CrushEngine must keep the chat-keyed policy gate",
            engineSource.text.contains("instanceKey == EnginePaths.CHAT_INSTANCE_KEY") &&
                engineSource.text.contains("instanceKey.isEmpty()") &&
                engineSource.text.contains("injectChatToolPolicy"),
        )

        // App-side half: Chat still auto-denies permission frames on the chat
        // pool. Code must not grow a copy, and no feature may own the engine
        // policy injection.
        val chatViewModel = chatSources().single { it.path.endsWith("ChatViewModel.kt") }
        assertTrue(
            "Chat auto-deny policy is missing",
            chatViewModel.text.contains("S4 DEFENSE LAYER") &&
                chatViewModel.text.contains("instanceKey == EnginePaths.CHAT_INSTANCE_KEY") &&
                chatViewModel.text.contains("resolvePermission(allow = false)"),
        )

        val featureSources = chatSources() + codeSources()
        val forbiddenOwnership = listOf(
            "injectChatToolPolicy",
            "CHAT_DISABLED_TOOLS",
            "disabled_tools",
            "EngineConfigInjector",
        )
        val violations = featureSources.flatMap { source ->
            forbiddenOwnership.filter { it in source.text }.map { "${source.path} references $it" }
        }
        assertTrue(
            "engine tool policy belongs to CORE, not a feature:\n" + violations.joinToString("\n"),
            violations.isEmpty(),
        )

        val codeViolations = codeSources().filter { source ->
            source.text.contains("resolvePermission(allow = false)") ||
                source.text.contains("chat deny-all") ||
                source.text.contains("EnginePaths.CHAT_INSTANCE_KEY")
        }.map { it.path }
        assertFalse(
            "CODE must not inherit or weaken Chat's conversation-only policy: $codeViolations",
            codeViolations.isNotEmpty(),
        )
    }
}
