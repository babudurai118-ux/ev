package com.durai.ev

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

object UITreeParser {

    private val BLOCKED_KEYWORDS = listOf(
        "pay", "transfer", "upi", "uninstall", "factory reset",
        "delete account", "erase all", "format", "send money"
    )

    fun parseActiveWindow(root: AccessibilityNodeInfo?): String {
        if (root == null) return "[]"
        val nodesArray = JSONArray()
        var index = 0

        fun traverse(node: AccessibilityNodeInfo?) {
            if (node == null || !node.isVisibleToUser) return

            val text = node.text?.toString()?.trim().orEmpty()
            val desc = node.contentDescription?.toString()?.trim().orEmpty()
            val clickable = node.isClickable
            val editable = node.isEditable
            val scrollable = node.isScrollable

            if (text.isNotEmpty() || desc.isNotEmpty() || clickable || editable || scrollable) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.width() > 0 && rect.height() > 0 && index < 120) {
                    val item = JSONObject().apply {
                        put("id", index++)
                        if (text.isNotEmpty()) put("t", text.take(70))
                        if (desc.isNotEmpty()) put("d", desc.take(50))
                        if (clickable) put("c", 1)
                        if (editable) put("e", 1)
                        if (scrollable) put("s", 1)
                        put("x", rect.centerX())
                        put("y", rect.centerY())
                    }
                    nodesArray.put(item)
                }
            }

            for (i in 0 until node.childCount) {
                traverse(node.getChild(i))
            }
        }

        traverse(root)
        return nodesArray.toString()
    }

    fun isSensitiveTarget(root: AccessibilityNodeInfo?, x: Int, y: Int): String? {
        if (root == null) return null
        var matchedLabel: String? = null

        fun inspect(node: AccessibilityNodeInfo?) {
            if (node == null || matchedLabel != null) return
            val rect = Rect()
            node.getBoundsInScreen(rect)
            if (rect.contains(x, y)) {
                val combined = "${node.text ?: ""} ${node.contentDescription ?: ""}".lowercase()
                val hit = BLOCKED_KEYWORDS.firstOrNull { combined.contains(it) }
                if (hit != null) {
                    matchedLabel = combined.trim().take(40)
                    return
                }
            }
            for (i in 0 until node.childCount) {
                inspect(node.getChild(i))
            }
        }

        inspect(root)
        return matchedLabel
    }
}
