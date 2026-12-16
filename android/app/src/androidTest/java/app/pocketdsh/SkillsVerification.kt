package app.pocketdsh

import org.json.JSONObject
import java.io.File
import java.util.UUID

internal fun verifySkills(cache: File) {
    val dir = File(cache, "skills-${UUID.randomUUID()}").apply { check(mkdir()) }
    try {
        val project = File(dir, "project")
        val home = File(dir, "home")
        fun put(path: String, content: String) = File(dir, path).apply {
            parentFile?.mkdirs()
            writeText(content)
        }
        val local = put("project/.dsh/skills/build/SKILL.md",
            "---\nname: build\ndescription: >-\n  Project <test>\n  instructions\n---\nlocal text")
        put("home/skills/build.md", "---\nname: build\ndescription: Global\n---\nglobal text")
        put("home/skills/manual.md", "---\nname: manual\ndescription: Hidden\ndisable-model-invocation: true\n---\nmanual text")
        put("home/skills/auto.md", "---\nname: auto\ndescription: Auto\nuser-invocable: false\n---\nauto text")
        put("home/skills/bad.md", "---\nname: bad\ndescription: [\n---\ninvalid")
        put("home/skills/legacy.md", "---\nname: legacy\ndescription: Test\nuserInvocable: true\n---\ninvalid")
        put("home/skills/.system/SKILL.md", "---\nname: system\ndescription: Internal\n---\ninvalid")
        val bundled = WorkspaceSkills(null, null, {}, "", "") { "offline manual" }
        check(bundled.userCatalog().length() == 1 && "offline manual" in bundled.load("pocketdsh-doc"))
        val skills = WorkspaceSkills(LocalHomeStorage(project), LocalHomeStorage(home), {}, "",
            "/manual /manual /auto /build/path 5/8")
        val request = JSONObject("""{"messages":[{"role":"user","content":"test"}]}""")
        val context = WorkspaceCompaction(request, false, null, {}) { _, _ -> error("Unexpected request") }
        val events = mutableListOf<JSONObject>()
        fun collect(event: String) { events.add(JSONObject(event).getJSONObject("context")) }
        skills.refresh(context, ::collect)
        check(events.size == 2)
        val catalog = events.first().getString("text")
        check(events.first().getJSONObject("source").getJSONArray("entries").length() == 2)
        check("Project &lt;test&gt; instructions" in catalog && "Global" !in catalog && "Hidden" !in catalog)
        check("manual text" in events.last().getString("text"))
        check("local text" !in request.toString() && "auto text" !in request.toString())
        check(runCatching { skills.load("manual") }.isFailure)
        check(runCatching { skills.load("../build") }.isFailure)
        check("auto text" in skills.load("auto"))
        check(".dsh/skills/build" in skills.load("build") && "local text" in skills.load("build"))
        skills.refresh(context, ::collect)
        check(events.size == 2)
        val next = WorkspaceSkills(LocalHomeStorage(project), LocalHomeStorage(home), {}, catalog, "")
        next.refresh(context, ::collect)
        check(events.size == 2)
        var step = 0
        val agent = WorkspaceAgent(LocalHomeStorage(project), null, File(dir, "journal"),
            JSONObject().put("openAI", false), {}, { error("Unexpected exchange") }, { body, consume ->
                val payload = JSONObject(body)
                check(payload.getJSONArray("tools").objects().any { it.getString("name") == "skill" })
                val first = ++step == 1
                check(step <= 2 && ("local text" in body) == !first)
                val block = if (first) """{"type":"tool_use","id":"skill-1","name":"skill","input":{"name":"build"}}"""
                    else """{"type":"text","text":"Done"}"""
                consume("""{"type":"content_block_start","index":0,"content_block":$block}""")
                val reason = if (first) "tool_use" else "end_turn"
                consume("""{"type":"message_delta","delta":{"stop_reason":"$reason"}}""")
                consume("""{"type":"message_stop"}""")
                null
            })
        check(agent.run("""{"system":"test","messages":[{"role":"user","content":"please build"}]}""") {} == null)
        check(step == 2)
        check(local.delete())
        next.invalidate()
        next.refresh(context, ::collect)
        check(events.size == 3 && "Global" in events.last().getString("text"))
        check("~/.dsh/skills" in next.load("build") && "global text" in next.load("build"))
        WorkspaceSkills(null, null, {}, catalog, "").refresh(context, ::collect)
        check(events.last().getJSONObject("source").getJSONArray("entries").length() == 0)
    } finally {
        dir.deleteRecursively()
    }
}
