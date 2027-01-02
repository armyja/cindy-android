package dev.armyja.cindylite.benchmark

import dev.armyja.cindylite.im.CompanionActor
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.*
import dev.armyja.cindylite.ui.BuddyDevices
import dev.armyja.cindylite.ui.validBuddyPortrait
import org.json.JSONArray
import org.json.JSONObject

/** Only the computer is simulated. The sheet, resource decoder, input validation,
 * confirmation dialogs and callbacks are shared with normal buddy conversations. */
internal class OfflineBuddySettings(private val actor: CompanionActor) : BuddyDevices {
    val target = BuddyModelTarget(actor.homeDeviceId, actor.externalId, actor.id, actor.name)
    override val computers = listOf(Computer(target.deviceId, "离线样例主机", "darwin", true, true, false))
    private val destination = BuddyDestination("destination", "演示电脑", true, false, true)
    private var memory = false
    private var moved = false
    private var revision = 0
    private val chain = """[{"harness":"codex","model":"sample","providerId":"sample","effort":"high","fastMode":false}]"""

    override suspend fun <T> withBuddyDevice(
        pc: Computer, target: BuddyModelTarget?, call: suspend (TaskRpc) -> T
    ): T {
        check((target == null || target == this.target) && pc == computers.single())
        return call(TaskRpc { channel, args ->
            when (channel) {
                "maker:remote-resources:manifest" -> JSONObject("""{"protocolVersion":1,"collections":[
                    {"id":"teammates","resourceKind":"bot","actions":[{"id":"open-create"}]},
                    {"id":"bot-groups","resourceKind":"bot-group","actions":[{"id":"create"}]}]}""")
                "maker:remote-resources:list" -> JSONObject("""{"collectionId":"teammates","items":[
                    {"ref":{"id":"demo","kind":"bot","collectionId":"teammates"},"display":{"title":"样例伙伴"}}]}""")
                "maker:remote-resources:get" -> page(args.getJSONObject(0).getJSONObject("ref"))
                "maker:remote-resources:invoke" -> submit(args.getJSONObject(0))
                "maker:list-available-agents" -> JSONArray().put("codex")
                "maker:provider:list" -> JSONObject("""{"providers":[{"id":"sample","name":"演示","connected":true,
                    "routing":{"codex":{}},"models":{"codex":[{"id":"sample"},{"id":"alternate"}]}}]}""")
                "maker:list-plugin-engines" -> JSONArray()
                "maker:model-favorites:get" -> JSONArray()
                else -> error("No external requests allowed")
            }
        })
    }

    private fun page(ref: JSONObject): JSONObject {
        val blocks = JSONArray()
        val actions = JSONArray()
        fun field(id: String, label: String, kind: String) =
            JSONObject().put("id", id).put("label", label).put("kind", kind)
        fun block(id: String, label: String, fields: JSONArray, values: JSONObject? = null) {
            val grant = "grant-$id-$revision"
            blocks.put(JSONObject().put("id", id).put("primitive", if (values != null) "form" else "action")
                .put("fallbackMarkdown", "").put("title", label)
                .put("data", JSONObject().put("actionId", grant).putOpt("values", values)))
            val action = JSONObject().put("id", grant).put("label", label).put("fields", fields)
            if (id == "delete") action.put("tone", "destructive").put("confirmation", JSONObject()
                .put("title", "确认删除样例伙伴？").put("body", "仅模拟确认流程").put("confirmLabel", "模拟删除"))
            actions.put(action)
        }
        val id = ref.getString("id")
        when (id) {
            "create" -> {
                block("create", "新建", JSONArray().put(field("name", "名字", "text"))
                    .put(field("avatarImageBase64", "头像", "text")),
                    JSONObject().put("name", "").put("avatarImageBase64", ""))
                blocks.getJSONObject(0).getJSONObject("data").put("creationModelChain", chain)
            }
            actor.externalId -> {
                block("profile", "保存", JSONArray().put(field("name", "名称", "text")),
                    JSONObject().put("name", actor.name))
                blocks.put(JSONObject().put("id", "avatar").put("primitive", "list").put("fallbackMarkdown", "")
                    .put("data", JSONObject().put("entries", JSONArray().put(JSONObject()
                        .put("id", "avatar").put("title", "头像").put("resourceId", "settings:$id/avatar")))))
                block("models", "保存", JSONArray().put(field("followsDefault", "跟随默认", "toggle"))
                    .put(field("modelChain", "模型链", "multiline")),
                    JSONObject().put("followsDefault", true).put("modelChain", chain))
                block("memory", "保存", JSONArray().put(field("memory", "记忆开关", "toggle")),
                    JSONObject().put("memory", memory))
                block("restart", "重启伙伴", JSONArray())
                block("delete", "删除伙伴", JSONArray().put(field("keepLocalProject", "保留本地项目目录与自动化", "toggle")))
            }
            "settings:${actor.externalId}/avatar" -> block("avatar", "保存", JSONArray()
                .put(field("avatarImageBase64", "头像", "text")), JSONObject().put("avatarImageBase64", ""))
            else -> error("Unknown sample page")
        }
        return JSONObject().put("ref", ref).put("display", JSONObject().put("title", actor.name))
            .put("revision", "v$revision").put("actions", actions).put("blocks", blocks)
    }

    private fun submit(request: JSONObject): JSONObject {
        if (request.opt("collectionId") == "bot-groups") {
            check(dev.armyja.cindylite.tasks.validGroupCreation(request))
            return JSONObject("""{"effects":[{"kind":"navigate","target":{"kind":"resource",
                "ref":{"collectionId":"bot-groups","kind":"bot-group","id":"sample-room"}}}]}""")
        }
        val grant = request.getString("actionId")
        check(grant.endsWith("-$revision"))
        val input = request.getJSONObject("input")
        when (grant) {
            "grant-create-$revision" -> {
                check(input.getString("name").isNotBlank() && input.getString("requestId").length >= 16)
                check(validBuddyPortrait(input.getString("avatarImageBase64")))
                revision++
                return JSONObject("""{"effects":[{"kind":"navigate","target":{"kind":"resource",
                    "ref":{"collectionId":"teammates","kind":"bot","id":"created-sample"}}}]}""")
            }
            "grant-avatar-$revision" -> check(validBuddyPortrait(input.getString("avatarImageBase64")))
            "grant-memory-$revision" -> memory = input.getBoolean("memory")
            "grant-delete-$revision" -> check(input.has("keepLocalProject"))
        }
        revision++
        return JSONObject().put("effects", JSONArray().put(JSONObject().put("kind", "refresh-collection")
            .put("collectionId", "teammates")))
    }

    override suspend fun buddyDestinations(pc: Computer, target: BuddyModelTarget) = listOf(destination)
    override suspend fun switchBuddyHome(
        pc: Computer, target: BuddyModelTarget, destination: BuddyDestination,
        choice: BuddyBusyChoice?, verifyOnly: Boolean
    ): BuddyMoveResult {
        check(target == this.target && destination == this.destination)
        return when {
            verifyOnly && moved -> BuddyMoveResult.MOVED
            choice == null -> BuddyMoveResult.BUSY
            else -> { moved = true; BuddyMoveResult.UNKNOWN }
        }
    }
}
