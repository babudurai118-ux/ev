package com.durai.ev

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent on-device memory store (ev_memory.json) that saves user profile facts,
 * facts learned during conversations via Gemini tool calls, and recent interaction logs.
 */
object MemoryManager {

    private const val FILE_NAME = "ev_memory.json"

    private const val DEFAULT_PROFILE =
        "Name: Durai Babu (call him Durai), age 16, Class 12 CS student living in Thiruvottiyur, Chennai, India. " +
        "Builds ESP32/Arduino robotics and AI projects via Termux and GitHub Actions. " +
        "Uses a rooted POCO X7 Pro (Dimensity 8400 Ultra, HyperOS) and CMF Buds 2a. " +
        "Prefers direct, concise, no-sugarcoating answers."

    private fun getFile(context: Context): File = File(context.filesDir, FILE_NAME)

    @Synchronized
    private fun loadRoot(context: Context): JSONObject {
        val file = getFile(context)
        if (!file.exists()) {
            val init = JSONObject().apply {
                put("profile", DEFAULT_PROFILE)
                put("facts", JSONArray())
                put("interactions", JSONArray())
            }
            saveRoot(context, init)
            return init
        }
        return try {
            JSONObject(file.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            JSONObject().apply {
                put("profile", DEFAULT_PROFILE)
                put("facts", JSONArray())
                put("interactions", JSONArray())
            }
        }
    }

    @Synchronized
    private fun saveRoot(context: Context, root: JSONObject) {
        try {
            getFile(context).writeText(root.toString(2), Charsets.UTF_8)
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun getProfileText(context: Context): String {
        return loadRoot(context).optString("profile", DEFAULT_PROFILE)
    }

    @Synchronized
    fun setProfileText(context: Context, text: String) {
        val root = loadRoot(context)
        root.put("profile", text.trim())
        saveRoot(context, root)
    }

    @Synchronized
    fun saveLearnedFact(context: Context, category: String, fact: String) {
        val cleanFact = fact.trim()
        if (cleanFact.isEmpty()) return
        val root = loadRoot(context)
        val facts = root.optJSONArray("facts") ?: JSONArray()

        // Avoid duplicate facts
        for (i in 0 until facts.length()) {
            val existing = facts.optJSONObject(i)?.optString("fact", "").orEmpty()
            if (existing.equals(cleanFact, ignoreCase = true)) return
        }

        val entry = JSONObject().apply {
            put("time", nowStamp())
            put("cat", category.ifBlank { "general" })
            put("fact", cleanFact)
        }
        facts.put(entry)

        // Cap at 80 learned facts to keep token footprint tiny
        val trimmed = JSONArray()
        val start = (facts.length() - 80).coerceAtLeast(0)
        for (i in start until facts.length()) {
            trimmed.put(facts.get(i))
        }
        root.put("facts", trimmed)
        saveRoot(context, root)
    }

    @Synchronized
    fun logInteraction(context: Context, userInput: String, assistantSummary: String) {
        val u = userInput.trim()
        val a = assistantSummary.trim()
        if (u.isEmpty() && a.isEmpty()) return

        val root = loadRoot(context)
        val logs = root.optJSONArray("interactions") ?: JSONArray()

        val entry = JSONObject().apply {
            put("time", nowStamp())
            if (u.isNotEmpty()) put("user", u.take(120))
            if (a.isNotEmpty()) put("ev", a.take(160))
        }
        logs.put(entry)

        // Keep last 25 interactions
        val trimmed = JSONArray()
        val start = (logs.length() - 25).coerceAtLeast(0)
        for (i in start until logs.length()) {
            trimmed.put(logs.get(i))
        }
        root.put("interactions", trimmed)
        saveRoot(context, root)
    }

    @Synchronized
    fun clearLearnedData(context: Context) {
        val root = loadRoot(context)
        root.put("facts", JSONArray())
        root.put("interactions", JSONArray())
        saveRoot(context, root)
    }

    @Synchronized
    fun getStatsSummary(context: Context): String {
        val root = loadRoot(context)
        val factsCount = root.optJSONArray("facts")?.length() ?: 0
        val logsCount = root.optJSONArray("interactions")?.length() ?: 0
        return "$factsCount saved facts, $logsCount recent interactions"
    }

    @Synchronized
    fun buildContextForPrompt(context: Context): String {
        val root = loadRoot(context)
        val sb = StringBuilder()
        val profile = root.optString("profile", DEFAULT_PROFILE).trim()
        if (profile.isNotEmpty()) {
            sb.append("USER PROFILE:
").append(profile).append("

")
        }

        val facts = root.optJSONArray("facts") ?: JSONArray()
        if (facts.length() > 0) {
            sb.append("LEARNED FACTS ABOUT USER:
")
            val start = (facts.length() - 25).coerceAtLeast(0)
            for (i in start until facts.length()) {
                val obj = facts.optJSONObject(i) ?: continue
                sb.append("- [").append(obj.optString("cat", "note")).append("] ")
                    .append(obj.optString("fact", "")).append("
")
            }
            sb.append("
")
        }

        val logs = root.optJSONArray("interactions") ?: JSONArray()
        if (logs.length() > 0) {
            sb.append("RECENT INTERACTIONS:
")
            val start = (logs.length() - 8).coerceAtLeast(0)
            for (i in start until logs.length()) {
                val obj = logs.optJSONObject(i) ?: continue
                sb.append("- (").append(obj.optString("time", "")).append(") ")
                val u = obj.optString("user", "")
                val e = obj.optString("ev", "")
                if (u.isNotEmpty()) sb.append("User: ").append(u).append(" | ")
                if (e.isNotEmpty()) sb.append("E.V: ").append(e)
                sb.append("
")
            }
        }
        return sb.toString().trim()
    }

    private fun nowStamp(): String {
        return SimpleDateFormat("MMM dd HH:mm", Locale.US).format(Date())
    }
}
