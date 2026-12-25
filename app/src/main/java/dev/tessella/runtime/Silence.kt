package dev.tessella.runtime

import dev.tessella.mods.MiniJson
import java.io.File

/**
 * Declarative per-package SDK silencer (`silence/<package>.json`, schema
 * `tessella-silence/1`, with backwards compatibility for legacy line files).
 *
 * Allows silencing hostile native libraries, JNI methods, SDK classes, or
 * holding static flags via data-driven per-package JSON rules without adding
 * hardcoded per-game branches in Kotlin/C++.
 *
 * Precedence:
 *   1. `silence/<package>.json` (explicitly overrides legacy file and defaults;
 *      setting `"enabled": false` or leaving all lists empty disables silencing)
 *   2. Legacy `silence/<package>` plain-text file
 *   3. Shipped defaults (data table)
 */
object Silence {

    const val SCHEMA = "tessella-silence/1"

    private const val CRISIS_FIRE =
        "libstub\nflag:android.support.v4.security.coM5#true=true"

    private val DEFAULTS = mapOf(
        "com.crisisfire.cmge.classichug" to CRISIS_FIRE,
        "com.crisisfire.android.uc" to CRISIS_FIRE,
    )

    data class FlagRule(
        val className: String,
        val fieldName: String,
        val value: String,
    ) {
        fun asHoldSpec(): String = "$className#$fieldName=$value"
    }

    data class RulesDocument(
        val enabled: Boolean = true,
        val libraries: List<String> = emptyList(),
        val methods: List<String> = emptyList(),
        val classes: List<String> = emptyList(),
        val flags: List<FlagRule> = emptyList(),
    )

    data class ValidationResult(
        val valid: Boolean,
        val isJson: Boolean,
        val ruleCount: Int = 0,
        val error: String? = null,
    )

    class Plan(
        /** Library, method, or class names for [GuestNatives.silence], one per line. */
        val silenced: String,
        /** Static fields to hold, "class#field=value". */
        val holds: List<String>,
        /** Explicitly declared hostile classes (also included in [silenced] when applicable). */
        val classes: List<String> = emptyList(),
    )

    enum class State {
        /** No user file; shipped default applies. */
        DEFAULT,

        /** A user JSON or legacy file exists and activates at least one rule. */
        EDITED,

        /** Disabled: no rules in force (no file/default, empty file, or JSON `"enabled": false`). */
        OFF,
    }

    fun jsonFile(packageName: String, root: File = GuestStorage.root()): File =
        File(root, "silence/$packageName.json")

    fun file(packageName: String, root: File = GuestStorage.root()): File =
        File(root, "silence/$packageName")

    /**
     * Effective raw text for [packageName] following strict precedence:
     * `<pkg>.json` > `<pkg>` > shipped defaults.
     */
    fun effective(packageName: String, root: File = GuestStorage.root()): String? {
        val json = jsonFile(packageName, root)
        if (json.isFile) {
            return runCatching { json.readText() }.getOrNull() ?: ""
        }
        val legacy = file(packageName, root)
        if (legacy.isFile) {
            return runCatching { legacy.readText() }.getOrNull() ?: ""
        }
        return DEFAULTS[packageName]
    }

    fun state(packageName: String, root: File = GuestStorage.root()): State {
        val json = jsonFile(packageName, root)
        if (json.isFile) {
            val text = runCatching { json.readText() }.getOrNull().orEmpty()
            return if (parse(text) == null) State.OFF else State.EDITED
        }
        val legacy = file(packageName, root)
        if (legacy.isFile) {
            val text = runCatching { legacy.readText() }.getOrNull().orEmpty()
            return if (parse(text) == null) State.OFF else State.EDITED
        }
        return if (DEFAULTS.containsKey(packageName)) State.DEFAULT else State.OFF
    }

    fun plan(packageName: String, root: File = GuestStorage.root()): Plan? =
        parse(effective(packageName, root) ?: return null)

    /**
     * Parses either declarative JSON (`tessella-silence/1`) or legacy line rules
     * safely without throwing on malformed input.
     */
    fun parse(text: String): Plan? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.startsWith("{")) {
            val doc = parseJsonDocument(trimmed) ?: return null
            if (!doc.enabled) return null
            return toPlan(doc)
        }
        val silenced = LinkedHashSet<String>()
        val holds = LinkedHashSet<String>()
        val classes = LinkedHashSet<String>()
        for (line in text.lineSequence()) {
            val entry = line.trim()
            if (entry.isEmpty() || entry.startsWith("#")) {
                continue
            }
            when {
                entry.startsWith("flag:") -> {
                    val spec = entry.removePrefix("flag:").trim()
                    if (isValidHoldSpec(spec)) holds.add(spec)
                }
                entry.startsWith("class:") -> {
                    val cls = entry.removePrefix("class:").trim()
                    if (cls.isNotEmpty()) {
                        classes.add(cls)
                        silenced.add(cls)
                    }
                }
                else -> silenced.add(entry)
            }
        }
        if (silenced.isEmpty() && holds.isEmpty()) {
            return null
        }
        return Plan(silenced.joinToString("\n"), holds.toList(), classes.toList())
    }

    fun parseJsonDocument(json: String): RulesDocument? {
        val root = runCatching { MiniJson.parse(json) as? Map<*, *> }.getOrNull() ?: return null
        val schema = root["schema"] as? String
        if (schema != null && !schema.startsWith("tessella-silence/")) {
            return null
        }
        val enabled = (root["enabled"] as? Boolean) ?: true
        val libraries = readStringList(root["libraries"])
        val methods = readStringList(root["methods"])
        val classes = readStringList(root["classes"])
        val flags = readFlags(root["flags"])
        return RulesDocument(
            enabled = enabled,
            libraries = libraries,
            methods = methods,
            classes = classes,
            flags = flags,
        )
    }

    fun validate(text: String): ValidationResult {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) {
            return ValidationResult(valid = true, isJson = false, ruleCount = 0)
        }
        if (trimmed.startsWith("{")) {
            val doc = parseJsonDocument(trimmed)
                ?: return ValidationResult(valid = false, isJson = true, error = "invalid_json")
            val count = doc.libraries.size + doc.methods.size + doc.classes.size + doc.flags.size
            return ValidationResult(valid = true, isJson = true, ruleCount = if (doc.enabled) count else 0)
        }
        val plan = parse(trimmed)
        val count = (plan?.silenced?.lineSequence()?.count { it.isNotBlank() } ?: 0) +
            (plan?.holds?.size ?: 0)
        return ValidationResult(valid = true, isJson = false, ruleCount = count)
    }

    fun toJson(doc: RulesDocument): String {
        val sb = StringBuilder(256)
        sb.append("{\n")
        sb.append("  \"schema\": \"").append(SCHEMA).append("\",\n")
        sb.append("  \"enabled\": ").append(doc.enabled).append(",\n")
        sb.append("  \"libraries\": ").append(formatStringArray(doc.libraries)).append(",\n")
        sb.append("  \"methods\": ").append(formatStringArray(doc.methods)).append(",\n")
        sb.append("  \"classes\": ").append(formatStringArray(doc.classes)).append(",\n")
        sb.append("  \"flags\": [")
        if (doc.flags.isNotEmpty()) {
            sb.append("\n")
            doc.flags.forEachIndexed { idx, f ->
                sb.append("    {\"class\": ").append(quote(f.className))
                    .append(", \"field\": ").append(quote(f.fieldName))
                    .append(", \"value\": ").append(quote(f.value)).append("}")
                if (idx < doc.flags.lastIndex) sb.append(',')
                sb.append("\n")
            }
            sb.append("  ")
        }
        sb.append("]\n}\n")
        return sb.toString()
    }

    fun templateJson(): String = toJson(
        RulesDocument(
            enabled = true,
            libraries = listOf("libadsdk.so"),
            methods = emptyList(),
            classes = emptyList(),
            flags = emptyList(),
        ),
    )

    /** Saves user rules atomically: JSON goes to `<pkg>.json`, legacy lines to `<pkg>`. */
    fun save(packageName: String, text: String, root: File = GuestStorage.root()) {
        val trimmed = text.trim()
        val json = jsonFile(packageName, root)
        val legacy = file(packageName, root)
        runCatching {
            json.parentFile?.mkdirs()
            if (trimmed.startsWith("{")) {
                json.writeText(text)
                legacy.delete()
            } else {
                legacy.writeText(text)
                json.delete()
            }
        }
    }

    /** Drops user overrides, restoring any shipped default for [packageName]. */
    fun reset(packageName: String, root: File = GuestStorage.root()) {
        runCatching { jsonFile(packageName, root).delete() }
        runCatching { file(packageName, root).delete() }
    }

    private fun toPlan(doc: RulesDocument): Plan? {
        val silenced = LinkedHashSet<String>()
        doc.libraries.forEach { silenced.add(it) }
        doc.methods.forEach { silenced.add(it) }
        doc.classes.forEach { silenced.add(it) }
        val holds = LinkedHashSet<String>()
        for (flag in doc.flags) {
            val spec = flag.asHoldSpec()
            if (isValidHoldSpec(spec)) holds.add(spec)
        }
        if (silenced.isEmpty() && holds.isEmpty()) return null
        return Plan(silenced.joinToString("\n"), holds.toList(), doc.classes)
    }

    private fun isValidHoldSpec(spec: String): Boolean {
        val hash = spec.indexOf('#')
        val eq = spec.indexOf('=', hash + 1)
        return hash > 0 && eq > hash + 1 && eq < spec.lastIndex
    }

    private fun readStringList(value: Any?): List<String> =
        (value as? List<*>).orEmpty()
            .mapNotNull { (it as? String)?.trim()?.takeIf { s -> s.isNotEmpty() } }
            .distinct()

    private fun readFlags(value: Any?): List<FlagRule> {
        val out = ArrayList<FlagRule>()
        for (item in (value as? List<*>).orEmpty()) {
            when (item) {
                is Map<*, *> -> {
                    val cls = (item["class"] as? String)?.trim().orEmpty()
                    val field = (item["field"] as? String)?.trim().orEmpty()
                    val v = item["value"]?.toString()?.trim().orEmpty()
                    if (cls.isNotEmpty() && field.isNotEmpty() && v.isNotEmpty()) {
                        out.add(FlagRule(cls, field, v))
                    }
                }
                is String -> {
                    val s = item.trim()
                    if (isValidHoldSpec(s)) {
                        val hash = s.indexOf('#')
                        val eq = s.indexOf('=', hash + 1)
                        out.add(FlagRule(s.substring(0, hash), s.substring(hash + 1, eq), s.substring(eq + 1)))
                    }
                }
            }
        }
        return out.distinct()
    }

    private fun formatStringArray(values: List<String>): String =
        values.joinToString(prefix = "[", postfix = "]", separator = ", ") { quote(it) }

    private fun quote(value: String): String = buildString(value.length + 2) {
        append('"')
        for (ch in value) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
        append('"')
    }
}
