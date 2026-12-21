package com.dynamicworld.reliability

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import org.json.JSONObject
import org.osnative.collections.data.CollectionStore
import org.osnative.collections.domain.CollectionDomainService
import java.util.UUID

class DomainReliabilityInstrumentation : Instrumentation() {
    private var checks = 0
    private fun expect(value: Boolean) { check(value); checks += 1 }
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val result = Bundle(); val name = "collections-reliability-${UUID.randomUUID()}.db"
        var store: CollectionStore? = null
        try {
            store = CollectionStore(targetContext, name)
            var service = CollectionDomainService(targetContext, store)
            val args = JSONObject().put("dataType", "TEXT").put("content", "actual content")
            expect(runCatching { service.add(args, "bad", "probe") }.isFailure)
            expect(store.list().isEmpty())
            expect(runCatching { service.add(JSONObject().put("dataType", "UNKNOWN"), "probe-unknown", "probe") }.isFailure)
            expect(runCatching { service.add(JSONObject().put("dataType", "FILE"), "probe-no-uri", "probe") }.isFailure)
            expect(store.list().isEmpty())
            store.writableDatabase.execSQL("""CREATE TRIGGER fail_receipt BEFORE INSERT ON operations
                WHEN NEW.operation_id = 'probe-add' BEGIN SELECT RAISE(ABORT, 'injected receipt failure'); END""")
            expect(runCatching { service.add(args, "probe-add", "probe") }.isFailure)
            expect(store.list().isEmpty() && !service.operation("probe-add").getBoolean("found"))
            store.writableDatabase.execSQL("DROP TRIGGER fail_receipt")
            service.add(args, "probe-add", "probe")
            val id = store.list().single().itemId
            store.close(); store = CollectionStore(targetContext, name)
            service = CollectionDomainService(targetContext, store)
            service.add(args, "probe-add", "probe")
            expect(store.list().single().itemId == id && store.list().single().content == "actual content")
            expect(service.operation("probe-add").getBoolean("found"))
            expect(runCatching { service.add(JSONObject().put("dataType", "TEXT").put("content", "different"), "probe-add", "probe") }.isFailure)
            expect(store.list().size == 1)
            expect(runCatching { service.add(JSONObject().put("dataType", "HYPER_LINK").put("content", "abc"), "probe-invalid-link", "probe") }.isFailure)
            expect(store.list().size == 1 && !service.operation("probe-invalid-link").getBoolean("found"))
            expect(runCatching { service.updateFromUi(id, "HYPER_LINK", "Draft", "abc", "", "OS", "probe-invalid-edit", 1) }.isFailure)
            expect(store.list().single().content == "actual content")
            val link = service.add(JSONObject().put("dataType", "HYPER_LINK").put("content", "HTTPS://example.com/path"), "probe-valid-link", "probe")
            expect(link.getJSONObject("result").getJSONObject("item").getString("linkUrl") == "HTTPS://example.com/path")
            val file = service.add(JSONObject().put("dataType", "FILE").put("uri", "content://example/document/1").put("sourceAppBundleName", "example.source"), "probe-content-uri", "probe")
            val fileItem = file.getJSONObject("result").getJSONObject("item")
            expect(fileItem.getString("uri") == "content://example/document/1" && fileItem.getString("sourceAppBundleName") == "example.source")
            val editing = service.get(id)!!
            val saved = service.updateFromUi(id, "TEXT", "Latest title", "new content", "", "OS",
                "probe-fresh-edit", editing.resourceVersion)!!
            expect(runCatching {
                service.updateFromUi(id, "TEXT", "Stale title", "stale replacement", "", "OS",
                    "probe-stale-edit", editing.resourceVersion)
            }.exceptionOrNull() is IllegalArgumentException)
            expect(service.get(id) == saved && !service.operation("probe-stale-edit").getBoolean("found"))
            val latest = service.updateFromUi(id, "TEXT", "Third title", "third content", "", "OS",
                "probe-next-edit", saved.resourceVersion)!!
            expect(service.updateFromUi(id, "TEXT", "Latest title", "new content", "", "OS",
                "probe-fresh-edit", editing.resourceVersion) == saved)
            expect(service.get(id) == latest)
            result.putString("domain_reliability", "passed"); result.putInt("checks", checks)
        } catch (error: Throwable) {
            result.putString("domain_reliability", "failed"); result.putString("error", error.stackTraceToString())
        } finally { store?.close(); targetContext.deleteDatabase(name) }
        finish(if (result.getString("domain_reliability") == "passed") Activity.RESULT_OK else Activity.RESULT_CANCELED, result)
    }
}
