package com.anvex.core.android.runtime.pi

import com.anvex.core.engine.BoltAction
import com.anvex.core.engine.PathSanitizer
import com.anvex.core.engine.SensitivePaths
import java.io.File
import org.json.JSONObject

/**
 * Maps Pi tool calls onto Anvex [BoltAction]s so the Pi engine inherits
 * the native harness's exact safety semantics through
 * CommandApprovalService + ActionSafetyPolicy:
 *
 *  - `write` / `edit`  -> FileAction (safe under the 2 MB budget)
 *  - `bash`            -> ShellAction (pattern-assessed like native shell)
 *  - `read`/`grep`/`find`/`ls` -> read-only ToolAction (safe)
 *  - MCP tools (`mcp__*`)      -> ToolAction("mcp") (approval required)
 *  - anything else             -> UnknownAction (approval required, fail-closed)
 *
 * Pure and deterministic — unit-tested on the JVM.
 */
object PiToolMapping {

    /** A user-facing approval question derived from a gateway confirm. */
    data class ApprovalAsk(
        val toolName: String,
        val action: BoltAction,
        val summary: String,
    )

    fun toBoltAction(toolName: String, input: JSONObject): BoltAction {
        val inputJson = input.toString()
        return when {
            toolName == "write" -> BoltAction.FileAction(
                content = input.optString("content"),
                filePath = input.optString("path"),
            )
            toolName == "edit" -> BoltAction.FileAction(
                // The fingerprint must cover the mutation; the edits array
                // stands in for the resulting content (Pi applies old->new
                // replacements itself after approval).
                content = input.optJSONArray("edits")?.toString() ?: inputJson,
                filePath = input.optString("path"),
            )
            toolName == "bash" -> BoltAction.ShellAction(content = input.optString("command"))
            toolName == "read" -> BoltAction.ToolAction("read", input.optString("path"))
            toolName == "grep" -> BoltAction.ToolAction(
                "search",
                listOf(input.optString("pattern"), input.optString("path")).filter { it.isNotBlank() }.joinToString(" in "),
            )
            toolName == "find" -> BoltAction.ToolAction("read", input.optString("pattern"))
            toolName == "ls" -> BoltAction.ToolAction("read", input.optString("path"))
            toolName == "web_search" -> BoltAction.ToolAction("search", input.optString("query"))
            toolName == "web_fetch" -> BoltAction.ToolAction("fetch", input.optString("url"))
            toolName == "search_code" -> BoltAction.ToolAction("search_code", input.optString("query"))
            toolName == "anvex_memory" -> BoltAction.ToolAction(
                "memory",
                listOf(input.optString("op"), input.optString("text").ifBlank { input.optString("id") })
                    .filter { it.isNotBlank() }
                    .joinToString(": "),
            )
            toolName == "mcp_list" -> BoltAction.ToolAction("mcp_list", "")
            toolName == "anvex_artifact" -> {
                val pathsArr = input.optJSONArray("paths")
                val paths = if (pathsArr != null) {
                    List(pathsArr.length()) { i -> pathsArr.optString(i) }.filter { it.isNotBlank() }
                } else emptyList()
                BoltAction.ArtifactAction(
                    content = input.optString("content"),
                    format = input.optString("format"),
                    outputName = input.optString("outputName"),
                    paths = paths,
                    title = input.optString("title"),
                    source = input.optString("source"),
                    durationSec = input.optInt("durationSec", 0),
                    fps = input.optInt("fps", 0),
                    width = input.optInt("width", 0),
                    height = input.optInt("height", 0),
                )
            }
            toolName == "mcp_call" -> BoltAction.ToolAction(
                "mcp",
                listOf(input.optString("server"), input.optString("tool"))
                    .filter { it.isNotBlank() }
                    .joinToString("/"),
            )
            toolName == "mcp" || toolName.startsWith("mcp__") -> BoltAction.ToolAction("mcp", toolName)
            else -> BoltAction.UnknownAction(toolName, inputJson)
        }
    }

    /**
     * v4.10.2 (second review #3): calls PiEngine must NEVER let
     * through, even with user approval — Pi runs its own tools in its
     * own process, so unlike the native engine there is no second
     * allowlist behind the approval gateway. Anything the native
     * `read` tool refuses (SensitivePaths) or that escapes the project
     * is denied outright here, before CommandApprovalService is even
     * consulted:
     *  - read/ls/grep: a sensitive or workspace-escaping path;
     *  - find: a sensitive pattern (`.env`, `*.pem`, …);
     *  - write/edit: a workspace-escaping path (sensitive NAMES are
     *    still writable — editing your own `.env` is legitimate work;
     *    only exfiltration reads are hard-denied), or a PROTECTED path:
     *    the native dispatcher refuses agent writes to `.git`, `.anvex`,
     *    `.anvex-pi` and any `.github/workflows` subtree outright, and
     *    Pi must not silently offer the same writes just because it runs
     *    its own tools (external audit M-01, 2026-11-05). The user can
     *    still edit those files manually in the editor UI;
     *  - bash: a command that references a sensitive file, or an
     *    absolute file argument outside the project (Pi works inside
     *    the project; `cat /etc/hosts` from Pi is not project work).
     * This does NOT make Pi bash equal to the native allowlist — Pi
     * bash is still a general shell, and a user-approved non-sensitive
     * command still runs. It closes the silent exfiltration hole:
     * previously `read .env` and `cat .env` through Pi were both SAFE
     * with no prompt at all, because ToolAction("read") always assesses
     * SAFE and bash went through ActionSafetyPolicy alone.
     */
    fun isHardDenied(toolName: String, input: JSONObject, projectRoot: File?): Boolean {
        return when (toolName) {
            "read", "ls" -> pathDenied(input.optString("path"), projectRoot, sensitiveDenied = true)
            "grep" -> pathDenied(input.optString("path"), projectRoot, sensitiveDenied = true)
            "find" -> {
                val pattern = input.optString("pattern")
                pattern.isNotBlank() && ((SensitivePaths.isSensitive(pattern) && !SensitivePaths.isReadableAttachment(pattern)) || pathDenied(pattern, projectRoot, sensitiveDenied = false))
            }
            "write", "edit" -> protectedPath(input.optString("path")) ||
                pathDenied(input.optString("path"), projectRoot, sensitiveDenied = false)
            "bash" -> bashDenied(input.optString("command"), projectRoot)
            else -> false
        }
    }

    /**
     * The native dispatcher's protected set (ActionDispatcher.isProtectedPath):
     * app/VCS metadata segments at any depth, plus any `.github/workflows`
     * subtree (those files run with repository secrets). Blank paths are
     * not protected here — pathDenied/Pi itself handles those.
     * SEC-004 (forensic audit, 2026-11-07): `.pi` joins the set — Pi
     * discovers project-local extensions/skills/prompts under `<cwd>/.pi`,
     * so the agent must never be able to plant them for the next launch.
     */
    private fun protectedPath(path: String): Boolean {
        if (path.isBlank()) return false
        val parts = path.replace('\\', '/').split('/')
        if (parts.any { it == ".git" || it == ".anvex" || it == ".anvex-pi" || it == ".pi" }) return true
        return SensitivePaths.isWorkflowPath(path)
    }

    /** True when [path] must not be touched: blank is not denied (Pi fails itself), otherwise sensitive or escaping. */
    private fun pathDenied(path: String, projectRoot: File?, sensitiveDenied: Boolean): Boolean {
        if (path.isBlank()) return false
        // v4.10.5 follow-up / Pi attachment fix: user attachments under
        // .anvex/attachments/ are readable sources (unless themselves secret
        // files) — see SensitivePaths.isReadableAttachment.
        if (sensitiveDenied && SensitivePaths.isSensitive(path) && !SensitivePaths.isReadableAttachment(path)) return true
        if (path.startsWith("/") || path.matches(Regex("^[A-Za-z]:.*"))) {
            val root = projectRoot?.canonicalFile ?: return true
            val target = runCatching { File(path).canonicalFile }.getOrNull() ?: return true
            return !(target == root || target.path.startsWith(root.path + File.separator))
        }
        // Relative: PathSanitizer rejects traversal that escapes the root
        // ("../x" -> null); "a/../b" normalizes inside and is fine.
        return PathSanitizer.sanitizeOrNull(path) == null
    }

    private fun bashDenied(command: String, projectRoot: File?): Boolean {
        if (command.isBlank()) return false
        // SEC-001 (forensic audit, 2026-11-07): the provider API key lives
        // in the Pi process environment under this exact name (driver.mjs
        // places it there for models.json interpolation). A bash command
        // that names it is reading the credential — never legitimate
        // project work, and never something a prompt should talk a user
        // into allowing. Hard-denied before any approval is consulted.
        // (Generic env dumps — printenv, $VAR — are approval-gated in
        // ActionSafetyPolicy; this name is denied outright.)
        if (command.contains("ANVEX_PI_API_KEY")) return true
        if (SensitivePaths.commandReferencesSensitiveOutsideExtracted(command)) return true
        val root = projectRoot?.canonicalFile
        val tokens = command.split(Regex("\\s+")).filter { it.isNotEmpty() }
            .map { it.trim('\'', '"') }
        // Skip the command word itself (an absolute binary path is fine);
        // every later absolute file argument must stay in the project
        // (including --flag=/abs/path shapes).
        for (token in tokens.drop(1)) {
            for (piece in token.split('=')) {
                if (!piece.startsWith("/")) continue
                if (root == null) return true
                val target = runCatching { File(piece).canonicalFile }.getOrNull() ?: return true
                if (!(target == root || target.path.startsWith(root.path + File.separator))) return true
            }
        }
        return false
    }

    /** Interpreter command words whose file argument is code execution. */
    private val SCRIPT_INTERPRETERS = setOf(
        "node", "nodejs", "deno", "bun", "python", "python2", "python3",
        "perl", "ruby", "php", "lua",
    )

    /**
     * Normalize a tool path to a project-relative form for session
     * bookkeeping: relative paths are cleaned (`./x`, duplicate slashes),
     * absolute paths inside [projectRoot] are relativized, and anything
     * escaping the project returns null. Pure string work — no filesystem.
     */
    fun normalizeProjectPath(path: String, projectRoot: File?): String? {
        if (path.isBlank()) return null
        var p = path.replace('\\', '/').trim()
        val isAbsolute = p.startsWith("/") || p.matches(Regex("^[A-Za-z]:/.*"))
        if (isAbsolute) {
            val root = projectRoot?.absolutePath?.replace('\\', '/')?.trimEnd('/') ?: return null
            if (p == root) return null
            if (!p.startsWith("$root/")) return null
            p = p.removePrefix("$root/")
        }
        val parts = mutableListOf<String>()
        for (seg in p.split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> return null
                else -> parts += seg
            }
        }
        return parts.joinToString("/").ifBlank { null }
    }

    /**
     * SEC-003 (forensic audit, 2026-11-07): true when [command] runs an
     * interpreter on a file that was written earlier in this session
     * ([writtenPaths], normalized project-relative). A file write under
     * the size budget assesses SAFE and an interpreter run on an existing
     * file assesses SAFE — combined, they are silent code execution of
     * model-written code. PiEngine forces a real approval prompt for
     * exactly this combination; scripts that predate the session are
     * unaffected.
     */
    fun executesWrittenScript(command: String, writtenPaths: Set<String>, projectRoot: File?): Boolean {
        if (command.isBlank() || writtenPaths.isEmpty()) return false
        val tokens = command.split(Regex("\\s+")).filter { it.isNotEmpty() }
            .map { it.trim('\'', '"') }
        val interpreterIndex = tokens.indexOfFirst {
            it.substringAfterLast('/').lowercase() in SCRIPT_INTERPRETERS
        }
        if (interpreterIndex < 0) return false
        return tokens.drop(interpreterIndex + 1).any { token ->
            // --flag=<path> and KEY=<path> shapes carry the path after '='.
            val candidate = if (token.contains('=')) token.substringAfter('=') else token
            normalizeProjectPath(candidate, projectRoot) in writtenPaths
        }
    }

    /**
     * Parses the gateway extension's confirm payload:
     *   line 1: `tool=<name>`, line 2: `input=<full JSON>`, then prose.
     * Returns null when the payload is not a gateway message (other
     * extensions' confirms are denied by the caller — fail-closed).
     * v4.10.2: line 2 used to be a 4000-char TRUNCATED compact JSON,
     * so any write/edit/bash over ~4 KB failed to parse and was
     * denied with no useful reason. The gateway now sends the full
     * JSON on line 2 (the 300-char compact form stays only in the
     * human-readable prose below it).
     */
    fun parseGatewayConfirm(message: String): Pair<String, JSONObject>? {
        val lines = message.lineSequence().toList()
        val tool = lines.getOrNull(0)?.takeIf { it.startsWith("tool=") }?.removePrefix("tool=")?.trim()
            ?: return null
        val inputRaw = lines.getOrNull(1)?.takeIf { it.startsWith("input=") }?.removePrefix("input=")
            ?: return null
        val input = runCatching { JSONObject(inputRaw) }.getOrNull() ?: return null
        return tool to input
    }

    /** Short human-readable rendering for the approval dialog. */
    fun summarize(toolName: String, input: JSONObject): String {
        val detail = when (toolName) {
            "bash" -> input.optString("command")
            "write", "edit", "read", "ls" -> input.optString("path")
            "grep", "find" -> input.optString("pattern")
            "web_search", "search_code" -> input.optString("query")
            "web_fetch" -> input.optString("url")
            "anvex_memory" -> listOf(input.optString("op"), input.optString("text").ifBlank { input.optString("id") })
                .filter { it.isNotBlank() }
                .joinToString(": ")
            "anvex_artifact" -> listOf(input.optString("format"), input.optString("outputName"))
                .filter { it.isNotBlank() }
                .joinToString(": ")
            "mcp_call" -> listOf(input.optString("server"), input.optString("tool"))
                .filter { it.isNotBlank() }
                .joinToString("/")
            "mcp_list" -> "list servers"
            else -> input.toString()
        }
        val trimmed = if (detail.length > 300) detail.take(300) + "…" else detail
        return if (trimmed.isBlank()) toolName else "$toolName: $trimmed"
    }
}
