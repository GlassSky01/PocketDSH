package app.pocketdsh

import android.graphics.Bitmap
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Packaged WebView smoke test for a disposable emulator. A synthetic chat
 * exercises the real bridge, without provider credentials or timer creation. */
internal fun WorkspaceLockVerification.verifyPanels(): String {
    val id = UUID.randomUUID().toString()
    val journal = AgentJournal(targetContext, AgentScope(id, ""))
    val fixtures = File(targetContext.cacheDir, "panel-undo-$id").apply { check(mkdir()) }
    val owner = checkNotNull(WorkspaceHistory.owner(id, "reply"))
    var activity = launch()
    fun evaluateJS(js: String) = evaluate(activity, js)
    fun waitFor(expression: String, label: String) {
        check(awaitState(30_000) { evaluateJS("Boolean($expression)") == "true" }) { "UI not ready: $label" }
    }
    fun visible(expression: String) {
        waitFor("((el)=>{if(!el)return false;const b=el.getBoundingClientRect();" +
            "return el.contains(document.elementFromPoint(b.x+b.width/2,b.y+b.height/2))})($expression)", "unobstructed button")
    }
    fun click(css: String) {
        val selector = JSONObject.quote(css)
        waitFor("document.querySelector($selector)", css)
        visible("document.querySelector($selector)")
        evaluateJS("document.querySelector($selector).click()")
    }
    fun button(label: String) {
        val find = "Array.from(document.querySelectorAll('button')).find(b=>!b.disabled && b.textContent.trim() === " +
            JSONObject.quote(label) + ")"
        waitFor(find, label)
        visible(find)
        evaluateJS("$find.click()")
    }
    val screenshots = File(targetContext.cacheDir, "panel-test").apply { mkdirs() }
    fun capture(name: String) {
        evaluateJS("window.__paint=false;requestAnimationFrame(()=>requestAnimationFrame(()=>{window.__paint=true}))")
        waitFor("window.__paint === true", "two frames")
        SystemClock.sleep(800)
        val image = checkNotNull(uiAutomation.takeScreenshot())
        try {
            File(screenshots, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        } finally { image.recycle() }
        val layout = """[...document.querySelectorAll('[role=menu],[role=dialog]')].every(box=>{
          const rect=box.getBoundingClientRect()
          return rect.width > 40 && rect.left >= -1 && rect.right <= innerWidth + 1 &&
            rect.top>= -1 && rect.bottom<=innerHeight + 1 &&
            [...box.querySelectorAll('input,select,textarea,button,article')].every(e=>{
                const b=e.getBoundingClientRect();return b.width===0||b.left>=rect.left-1&&b.right<=rect.right+1
            })
        })"""
        check(evaluateJS(layout) == "true") { "Overflow in $name" }
    }
    try {
        waitFor("document.querySelector('textarea') && window.PocketDSHNative", "chat")
        val storage = LocalHomeStorage(fixtures)
        val batch = WorkspaceTransaction(targetContext.fileTransactions) {}.retain(owner)
        val old = "previous".toByteArray()
        storage.write("会议记录.md") { it.write(old) }
        batch.put(ShellPath(storage, "会议记录.md", "会议记录.md"), old, "updated".toByteArray())
        batch.put(ShellPath(storage, "数据.bin", "数据.bin"), null, byteArrayOf(0, -1))
        batch.commit()
        journal.saveTasks(JSONArray("""[{"id":"task-1","subject":"核对文件清单","description":"检查输出格式",
            "status":"completed","owner":"reviewer","revision":3,"blockedBy":[],"writeScopes":[]}]"""))
        journal.save(JSONObject("""{"id":"fixture","name":"reviewer","role":"team","depth":1,"parent":"lead",
            "description":"核对工作区的修改记录","status":"completed","model":"local","readOnly":true,
            "turns":[{"id":"turn","prompt":"检查文件","answer":"已确认三处修改。","notices":[],"tools":[]}]}"""))
        evaluateJS("""
            (() => {
                const request=indexedDB.open('chat-demo');
                request.onsuccess=()=>{
                    const db=request.result, now=Date.now();
                    const summary={id:'$id',title:'本地协作验证',createdAt:now,updatedAt:now};
                    const tx=db.transaction(['sessions','sessionSummaries'],'readwrite');
                    tx.objectStore('sessions').put({...summary,rootMessageId:'q',messages:[
                      {id:'q',role:'user',createdAt:now,content:'检查工作区中的修改',files:[],parentId:null,selectedChildId:'reply'},
                      {id:'reply',role:'assistant',parentId:'q',createdAt:now,status:'done',blocks:[{type:'text',text:'已更新两个文件。'}],
                        toolResults:[{id:'fixture',name:'write',input:'{}',output:'ok',isError:false,workspaceChanges:[
                          {path:'会议记录.md',state:'text',added:1,deleted:1},{path:'数据.bin',state:'binary'}]}]}]});
                    tx.objectStore('sessionSummaries').put({...summary,fileIds:[]});
                    tx.oncomplete=()=>{
                      db.close();
                      const saved={};
                      for (const [key,value] of Object.entries({'pocket-dsh:active-session':'$id',
                            'pocket-dsh:home-dismissed':'1','chat-demo:locale':'zh-CN'})) {
                        saved[key]=localStorage.getItem(key);localStorage.setItem(key,value);
                      }
                      localStorage.setItem('test-$id',JSON.stringify(saved));
                      window.__uiReady=true;
                    };
                };
            })()
        """.trimIndent())
        waitFor("window.__uiReady", "fixture")
        runOnMainSync { activity.finish() }
        activity = launch()
        waitFor("document.body.innerText.includes('检查工作区中的修改')", "restored chat")
        val width = evaluateJS("innerWidth")
        SystemClock.sleep(500)
        if (evaluateJS("Boolean(document.querySelector('[role=dialog]'))") == "true") {
            click("[role=dialog] button[aria-label='关闭']")
            waitFor("!document.querySelector('[role=dialog]')", "settings closed")
        }
        button("撤销文件修改")
        waitFor("document.querySelectorAll('[role=dialog] li').length === 2", "turn backups")
        capture("file-changes")
        click("[role=dialog] button[aria-label='撤销 数据.bin']")
        waitFor("document.body.innerText.includes('将移除本轮新建的项目')", "single undo confirmation")
        button("取消")
        button("撤销本轮修改")
        waitFor("document.body.innerText.includes('剩余的 2 项修改')", "whole turn confirmation")
        capture("undo")
        button("取消")
        click("[role=dialog] button[aria-label='关闭']")
        click("button[aria-label='添加文件或调用指令']")
        waitFor("document.querySelector('[role=menu]')", "more menu")
        capture("composer")
        button("回收站")
        waitFor("document.querySelector('[role=dialog]') && !document.body.innerText.includes('正在读取备份')", "recycle bin")
        capture("trash")
        click("[role=dialog] button[aria-label='关闭']")
        click("button[aria-label='添加文件或调用指令']")
        button("Agent 协作")
        button("团队")
        waitFor("document.querySelector('[role=dialog] select') && document.body.innerText.includes('reviewer')", "team")
        capture("team")
        click("[role=dialog] button[aria-label='关闭']")
        click("button[aria-label='添加文件或调用指令']")
        button("定时任务")
        button("+ 新建定时任务")
        waitFor("document.querySelector('[role=dialog] input[type=datetime-local]')", "editor")
        evaluateJS("""
            (() => {
              const change=(el,value)=>{
                Object.getOwnPropertyDescriptor(Object.getPrototypeOf(el),'value').set.call(el,value);
                el.dispatchEvent(new Event('input',{bubbles:true}));
              };
              change(document.querySelector('[role=dialog] input'), '汇总笔记');
              change(document.querySelector('[role=dialog] textarea'),'整理工作区内本周新增的笔记。');
            })()
        """.trimIndent())
        capture("editor")
        evaluateJS("""
            (() => {
              const bridge = window.PocketDSHNative;
              const original = bridge.onmessage;
              bridge.onmessage = event => {
                const reply=JSON.parse(event.data);
                if(reply.error)window.__previewError=reply.error;
                original.call(bridge,event);
              };
            })()
        """.trimIndent())
        button("预览任务")
        waitFor("document.querySelector('[role=dialog] article,[role=dialog] [role=alert]')", "preview")
        check(evaluateJS("Boolean(document.querySelector('[role=dialog] article'))") == "true") {
            "Schedule preview failed: " + evaluateJS("window.__previewError || 'UI state changed'")
        }
        capture("preview")
        check(evaluateJS("document.querySelector('[role=dialog] article').innerText.includes('汇总笔记')") == "true")
        check(ScheduleReceiver.store(targetContext).perform("schedule_list", JSONObject(), AgentScope(id, ""), JSONObject())
            .getJSONArray("items").objects().none { it.getJSONObject("target").optString("sessionId") == id })
        return "PASS: packaged chat, team board, compact menus and calendar preview in $width CSS pixels.\n"
    } finally {
        runCatching {
            evaluateJS("""
                (() => {
                  const saved=JSON.parse(localStorage.getItem('test-$id')||'{}');
                  for (const [key,value] of Object.entries(saved)) {
                    if(value===null)localStorage.removeItem(key);else localStorage.setItem(key,value);
                  }
                  localStorage.removeItem('test-$id');
                  const request=indexedDB.open('chat-demo');
                  request.onsuccess=()=>{
                    const db=request.result,tx=db.transaction(['sessions','sessionSummaries'],'readwrite');
                    for(const store of ['sessions','sessionSummaries'])tx.objectStore(store).delete('$id');
                    tx.oncomplete=()=>{db.close();window.__panelsCleaned=true};
                  };
                })()
            """.trimIndent())
            awaitState { evaluateJS("window.__panelsCleaned") == "true" }
        }
        runOnMainSync { activity.finish() }
        AgentJournal.remove(targetContext, id)
        fixtures.deleteRecursively()
    }
}
