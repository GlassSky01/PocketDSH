package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject

/** Bounded JSON Schema subset shared by local tool inputs and workflow outputs. */
internal object ToolSchema {
    private val types = setOf("object", "array", "string", "number", "integer", "boolean", "null")
    private val keys = setOf("type", "description", "properties", "required", "additionalProperties",
        "items", "enum", "const", "oneOf", "title", "default")

    fun checkDefinition(schema: JSONObject, strict: Boolean = false) {
        val allowed = if (strict) keys - setOf("description", "title", "default") else keys
        require(schema.optString("type") == "object" && schema.toString().length <= 16_384) { "Expected an object schema." }
        var remaining = 256
        fun visit(node: JSONObject, depth: Int) {
            require(depth <= 12 && --remaining >= 0) { "Schema exceeds its complexity limit." }
            require(node.keys().asSequence().all { it in allowed }) { "Unsupported schema keyword." }
            if (node.has("type")) require(node.optString("type") in types) { "Invalid schema type." }
            if (node.has("additionalProperties")) require(node.get("additionalProperties") is Boolean)
            if (node.has("properties")) {
                val fields = node.getJSONObject("properties")
                for (key in fields.keys()) visit(fields.getJSONObject(key), depth + 1)
            }
            if (node.has("required")) {
                val required = node.getJSONArray("required")
                for (i in 0 until required.length()) require(required.get(i) is String)
            }
            if (node.has("items")) visit(node.getJSONObject("items"), depth + 1)
            if (node.has("enum")) require(node.getJSONArray("enum").length() in 1..128)
            if (node.has("oneOf")) {
                val choices = node.getJSONArray("oneOf")
                require(choices.length() in 1..32)
                for (i in 0 until choices.length()) visit(choices.getJSONObject(i), depth + 1)
            }
        }
        visit(schema, 0)
    }

    private fun equal(left: Any, right: Any): Boolean = when {
        left is Number && right is Number -> left.toString().toBigDecimal().compareTo(right.toString().toBigDecimal()) == 0
        left is JSONObject && right is JSONObject -> left.length() == right.length() &&
            left.keys().asSequence().all { key -> right.has(key) && equal(left.get(key), right.get(key)) }
        left is JSONArray && right is JSONArray -> left.length() == right.length() &&
            (0 until left.length()).all { equal(left.get(it), right.get(it)) }
        else -> left == right
    }

    fun checkValue(schema: JSONObject, value: JSONObject) {
        var remaining = 32_768
        fun valid(node: JSONObject, v: Any): Boolean {
            require(--remaining >= 0) { "Value exceeds schema validation limit." }
            val matches = when (node.optString("type")) {
                "" -> true
                "object" -> v is JSONObject
                "array" -> v is JSONArray
                "integer" -> v is Number && v.toDouble() % 1.0 == 0.0
                "number" -> v is Number
                "boolean" -> v is Boolean
                "string" -> v is String
                "null" -> v === JSONObject.NULL
                else -> false
            }
            if (!matches || node.has("const") && !equal(node.get("const"), v)) return false
            node.optJSONArray("enum")?.let { values ->
                if ((0 until values.length()).none { equal(values.get(it), v) }) return false
            }
            node.optJSONArray("oneOf")?.let { choices ->
                if ((0 until choices.length()).count { valid(choices.getJSONObject(it), v) } != 1) return false
            }
            if (v is JSONObject) {
                val fields = node.optJSONObject("properties")
                node.optJSONArray("required")?.let { required ->
                    for (i in 0 until required.length()) if (!v.has(required.getString(i))) return false
                }
                for (name in v.keys()) {
                    val field = fields?.optJSONObject(name)
                    if (field != null) {
                        if (!valid(field, v.get(name))) return false
                    } else if (!node.optBoolean("additionalProperties", true)) return false
                }
            }
            if (v is JSONArray) node.optJSONObject("items")?.let { items ->
                for (i in 0 until v.length()) if (!valid(items, v.get(i))) return false
            }
            return true
        }
        require(valid(schema, value)) { "JSON value does not match its schema." }
    }
}
