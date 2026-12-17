package app.pocketdsh

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CompletableFuture

/** One blocking question batch per stream. Only the matching live batch can resume it. */
internal class UserQuestions(private val onWait: (Boolean?) -> Unit = {}) {
    companion object {
        const val NAME = "ask_user_question"
        fun declaration(openAI: Boolean) = toolDeclaration(openAI, NAME,
            "Ask the user a concise question when you need confirmation, a choice, or missing information before proceeding. " +
            "An answer item with empty selected and no custom means the user skipped that question: continue without it, " +
            "do not ask it again, and do not treat the skip as permission.",
            JSONObject("""
              {"type":"object","required":["questions"],"additionalProperties":false,"properties":{
                "questions":{"type":"array","description":"Questions to ask the user before continuing.",
                  "items":{"type":"object","required":["id","question"],"additionalProperties":true,"properties":{
                    "id":{"type":"string","description":"Stable id for this question; echoed in the answer."},
                    "question":{"type":"string","description":"The specific question to ask the user."},
                    "header":{"type":"string","description":"Optional short heading for the question."},
                    "options":{"type":"array","description":"Optional choices. Put the recommended one first and append (Recommended) to its label.",
                      "items":{"type":"object","required":["label"],"additionalProperties":true,"properties":{
                        "label":{"type":"string","description":"Short user-facing option label."},
                        "description":{"type":"string","description":"One sentence explaining the tradeoff or impact."}
                      }}},
                    "multi_select":{"type":"boolean","description":"Whether the user may select more than one option. Defaults to false."}
                  }}
                }
              }}
            """))
    }

    private val actor = ThreadLocal<String>()
    private val gate = java.util.concurrent.locks.ReentrantLock(true)
    fun <T> asAgent(name: String, run: () -> T): T {
        actor.set(name)
        return try { run() } finally { actor.remove() }
    }

    private inner class Batch(val items: JSONArray, val approval: JSONObject? = null) {
        val agent = actor.get()
        val token = UUID.randomUUID().toString()
        val result = CompletableFuture<String>()
    }
    @Volatile private var pending: Batch? = null
    private var closed = false

    fun snapshot(): JSONObject? = pending?.takeUnless { it.result.isDone }?.let {
        JSONObject().put("token", it.token).put("questions", it.items).put("approval", it.approval).put("agent", it.agent)
    }

    fun ask(args: JSONObject): String {
        val items = args.getJSONArray("questions")
        require(items.length() > 0) { "ask_user_question requires at least one question" }
        val ids = mutableSetOf<String>()
        for (i in 0 until items.length()) {
            val item = items.getJSONObject(i)
            val id = item.opt("id")
            require(id is String && id.isNotBlank() && ids.add(id)) { "Each question needs a unique id" }
            require((item.opt("question") as? String)?.isNotBlank() == true) { "Missing question text" }
            require(!item.has("header") || item.opt("header") is String)
            require(!item.has("multi_select") || item.opt("multi_select") is Boolean)
            if (item.has("options")) {
                val options = item.getJSONArray("options")
                val labels = mutableSetOf<String>()
                for (j in 0 until options.length()) {
                    val option = options.getJSONObject(j)
                    val label = option.opt("label")
                    require(label is String && label.isNotBlank() && labels.add(label)) { "Expected distinct option labels" }
                    require(!option.has("description") || option.opt("description") is String)
                }
            }
        }
        return await(Batch(items))
    }

    // Approval uses its own decision channel. Model-generated choices cannot authorize an operation.
    fun approve(tool: String, args: JSONObject): Boolean =
        await(Batch(JSONArray(), JSONObject().put("tool", tool).put("arguments", args))) == "allow"

    @Synchronized
    fun decide(token: String, allow: Boolean) {
        val batch = checkNotNull(pending)
        require(batch.approval != null && batch.token == token)
        check(batch.result.complete(if (allow) "allow" else "reject"))
    }

    private fun await(batch: Batch): String {
        gate.lockInterruptibly()
        try {
            synchronized(this) {
                check(!closed && pending == null) { "Question unavailable" }
                pending = batch
            }
            return try {
                onWait(batch.approval != null)
                batch.result.get()
            } finally {
                pending = null
                onWait(null)
            }
        } finally {
            gate.unlock()
        }
    }

    @Synchronized
    fun answer(token: String, answers: JSONArray) {
        val batch = checkNotNull(pending)
        require(batch.approval == null && token == batch.token && answers.length() == batch.items.length())
        val normalized = JSONArray()
        for (i in 0 until answers.length()) {
            val question = batch.items.getJSONObject(i)
            val answer = answers.getJSONObject(i)
            require(answer.opt("id") == question.getString("id"))
            val selected = answer.getJSONArray("selected")
            val options = question.optJSONArray("options") ?: JSONArray()
            val allowed = (0 until options.length()).map { options.getJSONObject(it).getString("label") }.toMutableSet()
            require(question.optBoolean("multi_select") || selected.length() <= 1)
            for (j in 0 until selected.length()) require(allowed.remove(selected.get(j) as String))
            val custom = (answer.opt("custom") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            normalized.put(JSONObject().put("id", question.getString("id")).put("selected", selected).put("custom", custom))
        }
        check(batch.result.complete(JSONObject().put("answers", normalized).toString()))
    }

    @Synchronized
    fun close() {
        closed = true
        pending?.result?.cancel(false)
    }
}
