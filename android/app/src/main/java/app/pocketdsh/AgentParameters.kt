package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject

/** Compact declarations for native tools. A trailing ! marks a required key. */
internal fun parameters(vararg fields: Pair<String, String>): JSONObject {
    val schema = JSONObject().put("type", "object").put("additionalProperties", false)
    val properties = JSONObject()
    val required = JSONArray()
    for ((key, spec) in fields) {
        val name = key.removeSuffix("!")
        if (key != name) required.put(name)
        val kind = spec.substringBefore(' ')
        val value = when {
            kind.endsWith("[]") -> JSONObject().put("type", "array")
                .put("items", JSONObject().put("type", kind.removeSuffix("[]")))
            "|" in kind -> JSONObject().put("type", "string").put("enum", JSONArray(kind.split('|')))
            else -> JSONObject().put("type", kind)
        }
        if (" " in spec) value.put("description", spec.substringAfter(' '))
        properties.put(name, value)
    }
    return schema.put("properties", properties).put("required", required)
}
