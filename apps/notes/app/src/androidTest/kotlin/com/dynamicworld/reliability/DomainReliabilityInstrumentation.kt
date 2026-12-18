package com.dynamicworld.reliability

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import org.json.JSONObject
import org.osnative.notes.data.NoteStore
import org.osnative.notes.domain.NoteDomainService
import java.util.UUID

class DomainReliabilityInstrumentation : Instrumentation() {
    private var checks = 0
    private fun expect(condition: Boolean, message: () -> Any = { "Expectation failed" }) {
        check(condition, message)
        checks += 1
    }
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val result = Bundle()
        val name = "notes-reliability-${UUID.randomUUID()}.db"
        var store: NoteStore? = null
        try {
            store = NoteStore(targetContext, name)
            var service = NoteDomainService(targetContext, store)
            val args = JSONObject().put("title", "Probe").put("content", "original")
            expect(runCatching { service.create(args, "bad", "probe") }.isFailure)
            expect(store.list().isEmpty()) // An invalid receipt cannot leave an entity.
            val first = service.create(args, "probe-create", "probe")
            val id = first.getString("entityId")
            expect(service.create(args, "probe-create", "probe").getString("entityId") == id)
            expect(store.list().size == 1)
            store.writableDatabase.execSQL("""CREATE TRIGGER fail_receipt BEFORE INSERT ON operations
                WHEN NEW.operation_id = 'probe-append' BEGIN SELECT RAISE(ABORT, 'injected receipt failure'); END""")
            val append = JSONObject().put("entityId", id).put("text", "once")
            expect(runCatching { service.append(append, "probe-append", "probe") }.isFailure)
            expect(service.get(id)?.content == "original" && service.get(id)?.resourceVersion == 1)
            expect(!service.operation("probe-append").getBoolean("found"))
            store.writableDatabase.execSQL("DROP TRIGGER fail_receipt")
            service.append(append, "probe-append", "probe")
            store.close()
            store = NoteStore(targetContext, name)
            service = NoteDomainService(targetContext, store)
            service.append(append, "probe-append", "probe")
            expect(service.get(id)?.content == "original\nonce" && service.get(id)?.resourceVersion == 2)
            expect(service.operation("probe-append").getBoolean("found"))
            expect(runCatching { service.create(args.put("title", "different"), "probe-create", "probe") }.isFailure)
            expect(store.list().size == 1)
            service.setPinned(id, true, "probe-pin")
            val pinned = service.get(id)!!
            service.append(JSONObject().put("entityId", id).put("text", "after pin"), "probe-after-pin", "probe")
            // Replaying a pin after unrelated text edits must retain that text, and its
            // operation identity must not include an old title/content snapshot.
            expect(service.setPinned(id, true, "probe-pin")?.resourceVersion == pinned.resourceVersion)
            expect(service.get(id)?.content == "original\nonce\nafter pin")
            expect(service.get(id)?.pinned == true)
            val finalService = service
            val finalStore = store
            val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
            val barrier = java.util.concurrent.CyclicBarrier(2)
            val appendThread = Thread {
                try { repeat(30) { index ->
                    barrier.await()
                    finalService.append(JSONObject().put("entityId", id).put("text", "concurrent-$index"), "probe-concurrent-append-$index", "probe")
                } } catch (error: Throwable) { failure.set(error) }
            }
            val pinThread = Thread {
                try { repeat(30) { index ->
                    barrier.await()
                    finalService.setPinned(id, index % 2 == 0, "probe-concurrent-pin-$index")
                } } catch (error: Throwable) { failure.set(error) }
            }
            appendThread.start(); pinThread.start(); appendThread.join(); pinThread.join()
            failure.get()?.let { throw it }
            val body = finalService.get(id)!!.content
            repeat(30) { expect(body.lineSequence().count { line -> line == "concurrent-$it" } == 1) }
            expect(finalStore.list().size == 1)
            val editing = finalService.get(id)!!
            finalService.append(JSONObject().put("entityId", id).put("text", "arrived while editing"), "probe-editor-append", "probe")
            val latest = finalService.get(id)!!
            expect(runCatching {
                finalService.updateFromUi(id, editing.title, "stale editor replacement", editing.tags,
                    editing.pinned, "probe-stale-ui-edit", editing.resourceVersion)
            }.exceptionOrNull() is IllegalStateException)
            expect(finalService.get(id) == latest)
            expect(!finalService.operation("probe-stale-ui-edit").getBoolean("found"))
            val saved = finalService.updateFromUi(id, latest.title, "explicit fresh replacement", latest.tags,
                latest.pinned, "probe-fresh-ui-edit", latest.resourceVersion)!!
            finalService.append(JSONObject().put("entityId", id).put("text", "after editor save"), "probe-after-ui-save", "probe")
            val afterSave = finalService.get(id)!!
            expect(finalService.updateFromUi(id, latest.title, "explicit fresh replacement", latest.tags,
                latest.pinned, "probe-fresh-ui-edit", latest.resourceVersion) == saved)
            expect(finalService.get(id) == afterSave)
            result.putString("domain_reliability", "passed"); result.putInt("checks", checks)
        } catch (error: Throwable) {
            result.putString("domain_reliability", "failed"); result.putString("error", error.stackTraceToString())
        } finally {
            store?.close(); targetContext.deleteDatabase(name)
        }
        finish(if (result.getString("domain_reliability") == "passed") Activity.RESULT_OK else Activity.RESULT_CANCELED, result)
    }
}
