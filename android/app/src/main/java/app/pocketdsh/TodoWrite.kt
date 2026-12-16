package app.pocketdsh

import org.json.JSONObject

internal object TodoWrite {
    const val NAME = "todo_write"
    private val schema = """
        {"type":"object","required":["todos"],"additionalProperties":false,"properties":{
          "todos":{"type":"array","description":"The COMPLETE task list, replacing any previous list.",
            "items":{"type":"object","required":["content","status"],"additionalProperties":false,
              "properties":{
                "content":{"type":"string","description":"What the task is — a short imperative line."},
                "status":{"type":"string","enum":["pending","in_progress","completed"],
                  "description":"pending (not started) | in_progress (now) | completed (done)."}
              }
            }
          }
        }}
    """

    fun declaration(openAI: Boolean) = toolDeclaration(openAI, NAME,
        "Record and update a task list to plan multi-step work and show progress; skip it for trivial single-step tasks. " +
        "Add one todo per concrete step before you start. While work remains, keep the todos being worked on " +
        "`in_progress`, several only when work runs in parallel. Mark each todo `completed` as soon as it is done.",
        JSONObject(schema))

    fun execute(args: JSONObject): String {
        val todos = requireNotNull(args.optJSONArray("todos")) { "todos must be an array" }
        require(args.length() == 1) { "Unexpected todo_write argument" }
        val seen = mutableSetOf<String>()
        var active = 0
        var done = 0
        for (i in 0 until todos.length()) {
            val item = todos.getJSONObject(i)
            val content = (item.opt("content") as? String)?.trim().orEmpty()
            require(content.isNotEmpty()) { "todos[$i].content must be a non-empty string" }
            require(seen.add(content)) { "todos[$i].content duplicates ${JSONObject.quote(content)}" }
            when (item.opt("status")) {
                "pending" -> Unit
                "in_progress" -> active++
                "completed" -> done++
                else -> error("Invalid todos[$i].status")
            }
            require(item.length() == 2) { "Unexpected property in todos[$i]" }
        }
        return "Updated todo list: ${todos.length() - active - done} pending, $active in progress, $done completed."
    }
}
