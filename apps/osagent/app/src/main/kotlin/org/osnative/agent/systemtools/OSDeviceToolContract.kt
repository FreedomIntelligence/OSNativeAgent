package org.osnative.agent.systemtools

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class OSDeviceEntry(
    val name: String,
    val description: String,
    val sideEffect: String,
    val parameters: JSONObject,
)

data class OSDeviceSubtool(
    val name: String,
    val description: String,
    val sideEffect: String,
    val backend: String,
    val requiresUserPresence: Boolean,
    val parameters: JSONObject,
)

/**
 * Runtime view of the canonical contract packaged from the os-system-tools
 * Skill. Invalid or incomplete contracts fail at Agent startup, before a
 * capability can be advertised.
 */
class OSDeviceToolContract(context: Context) {
    private val root = context.assets.open(ASSET_NAME).bufferedReader().use { JSONObject(it.readText()) }
    private val entries: LinkedHashMap<String, OSDeviceEntry> = linkedMapOf()
    private val groups: LinkedHashMap<String, List<OSDeviceSubtool>> = linkedMapOf()
    private val subtools: LinkedHashMap<String, OSDeviceSubtool> = linkedMapOf()

    init {
        require(root.getString("provider") == "OS") { "system-tool provider must be OS" }
        require(root.getString("capability_prefix") == CAPABILITY_PREFIX) { "unexpected system-tool capability prefix" }
        val entryArray = root.getJSONArray("entry_tools")
        repeat(entryArray.length()) { index ->
            val value = entryArray.getJSONObject(index)
            val entry = OSDeviceEntry(
                name = value.getString("name"),
                description = value.getString("description"),
                sideEffect = value.getString("side_effect"),
                parameters = JSONObject(value.getJSONObject("parameters").toString()),
            )
            require(entries.put(entry.name, entry) == null) { "duplicate system entry ${entry.name}" }
        }
        require(entries.keys == ENTRY_TOOL_NAMES) { "system-tool entry set drifted from the frozen 8-entry contract" }

        val groupArray = root.getJSONArray("groups")
        repeat(groupArray.length()) { groupIndex ->
            val group = groupArray.getJSONObject(groupIndex)
            val schemaTool = group.getString("schema_tool")
            require(schemaTool in SCHEMA_TOOL_NAMES) { "unknown schema getter $schemaTool" }
            val values = group.getJSONArray("tools")
            val parsed = buildList {
                repeat(values.length()) { toolIndex ->
                    val value = values.getJSONObject(toolIndex)
                    val tool = OSDeviceSubtool(
                        name = value.getString("name"),
                        description = value.getString("description"),
                        sideEffect = value.getString("side_effect"),
                        backend = value.getString("backend"),
                        requiresUserPresence = value.optBoolean("requires_user_presence", false),
                        parameters = JSONObject(value.getJSONObject("parameters").toString()),
                    )
                    require(subtools.put(tool.name, tool) == null) { "duplicate system subtool ${tool.name}" }
                    add(tool)
                }
            }
            require(groups.put(schemaTool, parsed) == null) { "duplicate group $schemaTool" }
        }
        require(groups.keys == SCHEMA_TOOL_NAMES) { "system-tool schema group set drifted" }
        require(subtools.keys == SUBTOOL_NAMES) { "system-tool subtool set drifted from the frozen 24-tool contract" }
    }

    fun entry(name: String): OSDeviceEntry? = entries[name]

    fun entryList(): List<OSDeviceEntry> = entries.values.toList()

    fun subtool(name: String): OSDeviceSubtool? = subtools[name]

    fun schemaTools(schemaTool: String): JSONArray = JSONArray().apply {
        val definitions = groups[schemaTool] ?: throw IllegalArgumentException("unknown schema getter")
        definitions.forEach { tool ->
            put(JSONObject()
                .put("name", tool.name)
                .put("description", tool.description)
                .put("parameters", JSONObject(tool.parameters.toString())))
        }
    }

    companion object {
        const val ASSET_NAME = "tool-contract.json"
        const val CAPABILITY_PREFIX = "os.device_tools"
        val SCHEMA_TOOL_NAMES = linkedSetOf(
            "get_alarm_tool_schema",
            "get_calendar_tool_schema",
            "get_collection_tool_schema",
            "get_contact_tool_schema",
            "get_device_file_tool_schema",
            "get_note_tool_schema",
            "get_photo_tool_schema",
        )
        val ENTRY_TOOL_NAMES = LinkedHashSet(SCHEMA_TOOL_NAMES).apply { add("call_device_tool") }
        val SUBTOOL_NAMES = linkedSetOf(
            "create_alarm", "search_alarm", "modify_alarm", "delete_alarm",
            "create_calendar_event", "search_calendar_event", "modify_calendar_event", "delete_calendar_event",
            "add_collection", "query_collection", "delete_collection",
            "search_contact", "call_phone", "search_message", "send_message",
            "search_file", "upload_file", "save_file_to_file_manager",
            "create_note", "search_notes", "modify_note",
            "search_photo", "upload_photo", "save_photo_to_gallery",
        )

        fun capabilityId(entryName: String): String {
            require(entryName in ENTRY_TOOL_NAMES) { "unknown OS device entry" }
            return "$CAPABILITY_PREFIX.$entryName.v1"
        }
    }
}
