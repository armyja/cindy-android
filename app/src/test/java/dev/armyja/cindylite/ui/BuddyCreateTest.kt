package dev.armyja.cindylite.ui

import dev.armyja.cindylite.LocalizedTest
import dev.armyja.cindylite.im.CompanionActor
import dev.armyja.cindylite.net.Computer
import dev.armyja.cindylite.tasks.Buddy
import dev.armyja.cindylite.tasks.BuddyAction
import dev.armyja.cindylite.tasks.BuddyField
import dev.armyja.cindylite.tasks.BuddyPage
import dev.armyja.cindylite.tasks.BuddyPageIssue
import dev.armyja.cindylite.tasks.BuddyPanel
import dev.armyja.cindylite.tasks.BuddyReceipt
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BuddyCreateTest : LocalizedTest() {
    private fun pc(
        id: String = "mac-a",
        name: String = "Mac A",
        platform: String = "darwin",
        online: Boolean = true,
        enabled: Boolean = true
    ) = Computer(id = id, name = name, platform = platform, online = online, enabled = enabled, busy = false)

    private fun route(model: String = "model-a") = JSONObject()
        .put("harness", "codex")
        .put("model", model)
        .put("providerId", "provider-a")
        .put("effort", "high")
        .put("fastMode", false)

    private val defaultChain = JSONArray().put(route()).toString()
    private val otherChain = JSONArray().put(route("model-b")).toString()

    private fun field(
        id: String,
        kind: String = "text",
        required: Boolean = true,
        options: Map<String, String> = emptyMap()
    ) = BuddyField(id = id, label = id, kind = kind, required = required, options = options)

    private fun page(
        actionId: String = "action-1",
        revision: String = "rev-1",
        disabled: Boolean = false,
        chain: String? = defaultChain,
        extraFields: List<BuddyField> = emptyList(),
        values: Map<String, Any> = emptyMap()
    ): BuddyPage {
        val action = BuddyAction(
            id = actionId,
            label = "Create",
            fields = listOf(field("name"), field("avatarImageBase64")) + extraFields,
            disabled = disabled,
            destructive = false
        )
        val panel = BuddyPanel(
            id = "create",
            primitive = "form",
            title = "Create",
            text = "Create",
            action = action,
            values = mapOf<String, Any>("name" to "", "avatarImageBase64" to "") + values,
            creationModelChain = chain
        )
        return BuddyPage(id = "create", revision = revision, title = "Create", panels = listOf(panel))
    }

    private data class ApplyCall(
        val pc: Computer,
        val page: BuddyPage,
        val panel: BuddyPanel,
        val input: Map<String, Any>
    )

    private class FakeGateway(
        var hosts: List<Computer>,
        var loader: (Computer, Int) -> BuddyCreateLoaded
    ) : BuddyCreateGateway {
        val discovered = mutableListOf<List<Computer>>()
        val loads = mutableListOf<Computer>()
        val applies = mutableListOf<ApplyCall>()
        var applyHandler: (ApplyCall) -> BuddyReceipt = { BuddyReceipt("bot_created", null) }

        override suspend fun discover(candidates: List<Computer>): List<Computer> {
            discovered += candidates
            return hosts
        }

        override suspend fun load(pc: Computer): BuddyCreateLoaded {
            val call = loads.size + 1
            loads += pc
            return loader(pc, call)
        }

        override suspend fun apply(
            pc: Computer,
            page: BuddyPage,
            panel: BuddyPanel,
            input: Map<String, Any>
        ): BuddyReceipt {
            val call = ApplyCall(pc, page, panel, input)
            applies += call
            return applyHandler(call)
        }
    }

    private fun loaded(page: BuddyPage, names: List<String> = emptyList()) =
        BuddyCreateLoaded(page, names)

    @Test fun candidateHostsExcludeUnavailableMobileAndSharedDevicesAndPreferCurrent() {
        val computers = listOf(
            pc(id = "mac-b", name = "B"),
            pc(id = "phone", platform = "android"),
            pc(id = "offline", online = false),
            pc(id = "disabled", enabled = false),
            pc(id = "share:friend", name = "Shared"),
            pc(id = "mac-a", name = "A"),
            pc(id = "mac-a", name = "A duplicate")
        )
        assertEquals(listOf("mac-a", "mac-b"), buddyCreationCandidateHosts(computers, "mac-a").map { it.id })
        assertEquals(listOf("mac-b", "mac-a"), buddyCreationCandidateHosts(computers, "mac-b").map { it.id })
        assertTrue(buddyCreationCandidateHosts(emptyList()).isEmpty())
    }

    @Test fun formOnlyAcceptsEnabledCreateActionWithNameAndAvatarFields() {
        val valid = buddyCreateForm(page())
        assertNotNull(valid)
        assertEquals("name", valid!!.nameField.id)
        assertEquals("avatarImageBase64", valid.avatarField.id)
        assertNull(buddyCreateForm(page(disabled = true)))
        val withoutName = BuddyPage(
            "create", "rev", "Create", listOf(BuddyPanel(
                "create", "form", "Create", "",
                action = BuddyAction("a", "Create", listOf(field("avatarImageBase64")), false, false)
            ))
        )
        assertNull(buddyCreateForm(withoutName))
        assertNull(buddyCreateForm(page(extraFields = listOf(field("extra", kind = "unknown", required = false)))))
        val extra = buddyCreateForm(page(extraFields = listOf(
            field("note", kind = "multiline", required = false),
            field("enabled", kind = "toggle", required = false),
            field("visibility", kind = "select", required = false, options = mapOf("public" to "Public"))
        )))
        assertNotNull(extra)
        assertEquals(3, extra!!.extraFields.size)
    }

    @Test fun validationNormalizesNamesRequiresAvatarAndChecksModelPresence() {
        val form = buddyCreateForm(page(chain = "[]"))!!
        val names = buddyNameKeys(listOf("  Nova  ", "ALREADY"))
        fun validate(
            name: String = "Fresh",
            avatar: String = "avatar",
            followsDefault: Boolean = false,
            chain: String = otherChain
        ) = validateBuddyCreateValues(
            form,
            BuddyCreateFieldValues(
                name = name,
                avatar = avatar,
                followsDefault = followsDefault,
                modelChain = chain
            ),
            names,
            ::validBuddyChain
        )

        assertEquals(BuddyCreateProblem.NAME_REQUIRED, validate(name = "   "))
        assertEquals(BuddyCreateProblem.NAME_TOO_LONG, validate(name = "x".repeat(201)))
        assertNull(validate(name = "x".repeat(200)))
        assertEquals(BuddyCreateProblem.NAME_TAKEN, validate(name = " nova "))
        assertEquals(BuddyCreateProblem.AVATAR_REQUIRED, validate(avatar = " "))
        assertEquals(BuddyCreateProblem.AVATAR_INVALID, validate(avatar = "a".repeat(55_001)))
        assertEquals(BuddyCreateProblem.MODEL_MISSING, validate(followsDefault = true, chain = "[]"))
        assertEquals(BuddyCreateProblem.MODEL_MISSING, validate(followsDefault = false, chain = "not-json"))
        assertEquals(BuddyCreateProblem.MODEL_MISSING, validate(followsDefault = false, chain = "[]"))
        assertNull(validate(followsDefault = false, chain = otherChain))

        val defaultForm = buddyCreateForm(page(chain = defaultChain))!!
        assertNull(validateBuddyCreateValues(
            defaultForm,
            BuddyCreateFieldValues(name = "Fresh", avatar = "avatar", followsDefault = true, modelChain = "[]"),
            names,
            ::validBuddyChain
        ))
        // Hosts without a model chain do not require one.
        val noModelForm = buddyCreateForm(page(chain = null))!!
        assertNull(validateBuddyCreateValues(
            noModelForm,
            BuddyCreateFieldValues(name = "Fresh", avatar = "avatar"),
            names,
            ::validBuddyChain
        ))
    }

    @Test fun extraDeclaredFieldsAreValidatedAndSerializedWithoutTrustingUnknownInput() {
        val extraFields = listOf(
            field("note", kind = "multiline", required = true),
            field("enabled", kind = "toggle", required = false),
            field("visibility", kind = "select", required = true, options = mapOf("public" to "Public", "private" to "Private"))
        )
        val form = buddyCreateForm(page(extraFields = extraFields, values = mapOf("enabled" to true)))!!
        val base = BuddyCreateFieldValues(name = "  Nova  ", avatar = "avatar")
        assertEquals(
            BuddyCreateProblem.FIELD_REQUIRED,
            validateBuddyCreateValues(form, base, emptySet(), ::validBuddyChain)
        )
        val missingSelect = base.copy(extraText = mapOf("note" to "Hello"))
        assertEquals(
            BuddyCreateProblem.FIELD_REQUIRED,
            validateBuddyCreateValues(form, missingSelect, emptySet(), ::validBuddyChain)
        )
        val invalidSelect = base.copy(extraText = mapOf("note" to "Hello", "visibility" to "secret"))
        assertEquals(
            BuddyCreateProblem.INVALID_PARAMS,
            validateBuddyCreateValues(form, invalidSelect, emptySet(), ::validBuddyChain)
        )
        val values = base.copy(
            extraText = mapOf("note" to "Hello", "visibility" to "public"),
            extraToggle = mapOf("enabled" to false),
            followsDefault = false,
            modelChain = otherChain
        )
        assertNull(validateBuddyCreateValues(form, values, emptySet(), ::validBuddyChain))
        val input = buildBuddyCreateInput(form, values, "request_id_123456")
        assertEquals("Nova", input["name"])
        assertEquals("avatar", input["avatarImageBase64"])
        assertEquals("Hello", input["note"])
        assertEquals(false, input["enabled"])
        assertEquals("public", input["visibility"])
        assertEquals(otherChain, input["modelChain"])
        assertEquals("request_id_123456", input["requestId"])
        val defaultInput = buildBuddyCreateInput(
            form,
            values.copy(followsDefault = true),
            "request_id_123456"
        )
        assertFalse(defaultInput.containsKey("modelChain"))
    }

    @Test fun requestIdsAndCreatedIdsUseProtocolSafeShapes() {
        assertTrue(buddyCreateRequestIdValid("request_id_123456"))
        assertTrue(buddyCreateRequestIdValid("A".repeat(80)))
        assertFalse(buddyCreateRequestIdValid("short"))
        assertFalse(buddyCreateRequestIdValid("bad/slash/123456"))
        assertFalse(buddyCreateRequestIdValid("A".repeat(81)))
        assertTrue(buddyCreateTargetIdValid("bot_mobile_abc-123"))
        assertFalse(buddyCreateTargetIdValid(null))
        assertFalse(buddyCreateTargetIdValid(""))
        assertFalse(buddyCreateTargetIdValid("create"))
        assertFalse(buddyCreateTargetIdValid("bad/id"))
        assertFalse(buddyCreateTargetIdValid("A".repeat(129)))
    }

    @Test fun slowOrFailedHostsDoNotBlockOtherDiscoveryOrReorderThePreferredComputer() = runTest {
        var active = 0
        var peak = 0
        val candidates = (1..6).map { pc(id = "host-$it") }
        val results = probeBuddyHosts(candidates) { host ->
            active++
            peak = maxOf(active, peak)
            try {
                when (host.id) {
                    "host-1" -> { delay(500); true }
                    "host-2" -> { delay(20_000); true }
                    "host-3" -> throw java.io.IOException()
                    "host-4" -> false
                    else -> { delay(10); true }
                }
            } finally {
                active--
            }
        }
        assertEquals(listOf("host-1", "host-5", "host-6"), results.map { it.id })
        assertEquals(3, peak)
        assertEquals(0, active)
    }

    @Test fun manifestProbeRequiresTeammatesOpenCreateAction() {
        fun manifest(protocol: Int = 1, collection: String = "teammates", kind: String = "bot", action: String = "open-create") =
            JSONObject().put("protocolVersion", protocol).put("collections", JSONArray().put(
                JSONObject().put("id", collection).put("resourceKind", kind)
                    .put("actions", JSONArray().put(JSONObject().put("id", action)))
            ))

        assertTrue(supportsBuddyCreateManifest(manifest()))
        assertFalse(supportsBuddyCreateManifest(manifest(protocol = 2)))
        assertFalse(supportsBuddyCreateManifest(manifest(collection = "projects")))
        assertFalse(supportsBuddyCreateManifest(manifest(kind = "group")))
        assertFalse(supportsBuddyCreateManifest(manifest(action = "settings")))
        assertFalse(supportsBuddyCreateManifest(null))
        val args = buddyCreateManifestArgs("zh-CN")
        assertEquals(1, args.length())
        val client = args.getJSONObject(0).getJSONObject("client")
        assertEquals(1, client.getInt("protocolVersion"))
        assertEquals("zh-CN", client.getString("locale"))
        assertTrue(client.getJSONArray("primitives").length() > 0)
    }

    @Test fun startLoadsFirstCompatibleHostAndGeneratesInitialPortraitWithoutDirtyingTheForm() = runTest {
        val host = pc()
        val gateway = FakeGateway(listOf(host)) { _, call -> loaded(page(actionId = "action-$call")) }
        val controller = BuddyCreateController(gateway, ::validBuddyChain) { "request_id_123456" }

        controller.start(listOf(host))

        val state = controller.state
        assertFalse(state.discovering)
        assertFalse(state.loading)
        assertEquals(listOf(host), state.compatibleHosts)
        assertEquals(host, state.selectedHost)
        assertNotNull(state.form)
        assertEquals("action-1", state.form!!.action.id)
        assertEquals(1, gateway.loads.size)
        assertFalse(controller.isDirty())
        assertEquals(BuddyCreateProblem.NAME_REQUIRED, controller.validationProblem())

        controller.setInitialPortrait("other-host", "stale")
        assertEquals("", controller.state.values.avatar)
        controller.setInitialPortrait(host.id, "initial-portrait")
        assertEquals("initial-portrait", controller.state.values.avatar)
        assertFalse(controller.isDirty())
        controller.updateAvatar("changed-portrait")
        assertTrue(controller.isDirty())
        controller.setInitialPortrait(host.id, "late")
        assertEquals("changed-portrait", controller.state.values.avatar)
    }

    @Test fun noCompatibleHostAndDiscoveryFailureKeepRetryableState() = runTest {
        val host = pc()
        val gateway = FakeGateway(emptyList()) { _, call -> loaded(page(actionId = "action-$call")) }
        val controller = BuddyCreateController(gateway, ::validBuddyChain) { "request_id_123456" }
        controller.start(listOf(host))
        assertEquals(BuddyCreateProblem.NO_HOST, controller.state.issue)
        assertNull(controller.state.form)

        gateway.hosts = listOf(host)
        controller.start(listOf(host))
        assertNull(controller.state.issue)
        assertNotNull(controller.state.form)
        assertEquals(host, controller.state.selectedHost)
    }

    @Test fun initialLoadFailureCanReloadWithoutLosingHostSelection() = runTest {
        val host = pc()
        val gateway = FakeGateway(listOf(host)) { _, call ->
            if (call == 1) throw BuddyPageIssue("OFFLINE", "offline")
            loaded(page(actionId = "action-$call"))
        }
        val controller = BuddyCreateController(gateway, ::validBuddyChain) { "request_id_123456" }
        controller.start(listOf(host))
        assertNull(controller.state.form)
        assertEquals(host, controller.state.selectedHost)
        assertEquals(BuddyCreateProblem.OFFLINE, controller.state.issue)

        controller.reload()
        assertNull(controller.state.issue)
        assertNotNull(controller.state.form)
        assertEquals("action-2", controller.state.form!!.action.id)
    }

    @Test fun submitFreshlyLoadsBoundActionAndSendsTrimmedImmutableFieldsWithRequestId() = runTest {
        val host = pc()
        val gateway = FakeGateway(listOf(host)) { _, call -> loaded(page(actionId = "action-$call")) }
        val controller = BuddyCreateController(gateway, ::validBuddyChain) { "request_id_123456" }
        controller.start(listOf(host))
        controller.setInitialPortrait(host.id, "portrait")
        controller.updateName("  Nova  ")

        controller.submit()

        assertEquals(2, gateway.loads.size)
        assertEquals(1, gateway.applies.size)
        val apply = gateway.applies.single()
        assertEquals(host, apply.pc)
        assertEquals("action-2", apply.panel.action!!.id)
        assertEquals("action-2", apply.page.panels.single().action!!.id)
        assertEquals("Nova", apply.input["name"])
        assertEquals("portrait", apply.input["avatarImageBase64"])
        assertEquals("request_id_123456", apply.input["requestId"])
        assertFalse(apply.input.containsKey("modelChain"))
        assertEquals(BuddyCreateSuccess("bot_created", null), controller.state.success)
        assertNull(controller.state.pending)
        assertFalse(controller.state.frozen)
    }

    @Test fun customModelChainIsSentOnlyWhenNotFollowingDefault() = runTest {
        val host = pc()
        val gateway = FakeGateway(listOf(host)) { _, call -> loaded(page(actionId = "action-$call")) }
        val controller = BuddyCreateController(gateway, ::validBuddyChain) { "request_id_123456" }
        controller.start(listOf(host))
        controller.setInitialPortrait(host.id, "portrait")
        controller.updateName("Nova")
        controller.updateModelChain(followsDefault = false, modelChain = "[]")
        assertEquals(BuddyCreateProblem.MODEL_MISSING, controller.validationProblem())
        controller.submit()
        assertTrue(gateway.applies.isEmpty())

        controller.updateModelChain(followsDefault = false, modelChain = otherChain)
        assertNull(controller.validationProblem())
        controller.submit()
        assertEquals(1, gateway.applies.size)
        assertEquals(otherChain, gateway.applies.single().input["modelChain"])
    }

    @Test fun freshNameCollisionBlocksBeforeWriteWithoutConsumingANewRequest() = runTest {
        val host = pc()
        val gateway = FakeGateway(listOf(host)) { _, call ->
            loaded(
                page(actionId = "action-$call"),
                names = if (call == 1) emptyList() else listOf("  nova ")
            )
        }
        val controller = BuddyCreateController(gateway, ::validBuddyChain) { "request_id_123456" }
        controller.start(listOf(host))
        controller.setInitialPortrait(host.id, "portrait")
        controller.updateName("Nova")

        controller.submit()

        assertEquals(2, gateway.loads.size)
        assertTrue(gateway.applies.isEmpty())
        assertTrue(controller.state.nameTaken)
        assertEquals(BuddyCreateProblem.NAME_TAKEN, controller.state.issue)
        assertNull(controller.state.pending)
        assertEquals("Nova", controller.state.values.name)
    }

    @Test fun alreadyExistsKeepsInputClearsPendingAndNextEditUsesNewRequestId() = runTest {
        val host = pc()
        val gateway = FakeGateway(listOf(host)) { _, call -> loaded(page(actionId = "action-$call")) }
        val ids = ArrayDeque(listOf("request_id_000001", "request_id_000002"))
        val controller = BuddyCreateController(gateway, ::validBuddyChain) { ids.removeFirst() }
        gateway.applyHandler = { throw BuddyPageIssue("ALREADY_EXISTS", "exists") }
        controller.start(listOf(host))
        controller.setInitialPortrait(host.id, "portrait")
        controller.updateName("Nova")

        controller.submit()

        assertTrue(controller.state.nameTaken)
        assertNull(controller.state.pending)
        assertFalse(controller.state.frozen)
        assertEquals(BuddyCreateProblem.NAME_TAKEN, controller.state.issue)
        assertEquals("Nova", controller.state.values.name)
        assertEquals(1, gateway.applies.size)
        val firstInput = gateway.applies.single().input
        assertEquals("request_id_000001", firstInput["requestId"])

        // Retrying the unchanged rejected form performs no read or write.
        controller.submit()
        assertEquals(2, gateway.loads.size)
        assertEquals(1, gateway.applies.size)

        gateway.applyHandler = { call ->
            assertEquals("request_id_000002", call.input["requestId"])
            BuddyReceipt("bot_created_2", "Created")
        }
        controller.updateName("Nova Two")
        assertFalse(controller.state.nameTaken)
        controller.submit()
        assertEquals(2, gateway.applies.size)
        val second = gateway.applies.last()
        assertEquals("action-3", second.panel.action!!.id)
        assertEquals("action-3", second.page.panels.single().action!!.id)
        assertEquals("Nova Two", second.input["name"])
        assertEquals("request_id_000002", second.input["requestId"])
        assertEquals("Created", controller.state.success?.notice)
    }

    @Test fun deterministicHostErrorsClearPendingAndPreserveFieldsForEdit() = runTest {
        val host = pc()
        val cases = listOf(
            Triple("INVALID_PARAMS", BuddyCreateProblem.INVALID_PARAMS, false),
            Triple("PRECONDITION_FAILED", BuddyCreateProblem.CHANGED, false),
            Triple("UNSUPPORTED", BuddyCreateProblem.UNSUPPORTED, false)
        )
        for ((code, problem, nameTaken) in cases) {
            val gateway = FakeGateway(listOf(host)) { _, call -> loaded(page(actionId = "action-$call")) }
            gateway.applyHandler = { throw BuddyPageIssue(code, code) }
            val controller = BuddyCreateController(gateway, ::validBuddyChain) { "request_id_123456" }
            controller.start(listOf(host))
            controller.setInitialPortrait(host.id, "portrait")
            controller.updateName("Nova")
            controller.submit()
            assertEquals(code, problem, controller.state.issue)
            assertEquals(nameTaken, controller.state.nameTaken)
            assertNull(controller.state.pending)
            assertFalse(controller.state.frozen)
            assertEquals("Nova", controller.state.values.name)
            assertEquals("portrait", controller.state.values.avatar)
        }
    }

    @Test fun offlineRetainsPendingAndRetryRefreshesActionWithSameRequestId() = runTest {
        val host = pc()
        val gateway = FakeGateway(listOf(host)) { _, call -> loaded(page(actionId = "action-$call")) }
        var generated = 0
        val controller = BuddyCreateController(gateway, ::validBuddyChain) {
            generated++
            if (generated == 1) "request_id_000001" else "request_id_000002"
        }
        var fail = true
        gateway.applyHandler = {
            if (fail) throw BuddyPageIssue("OFFLINE", "offline")
            BuddyReceipt("bot_created", null)
        }
        controller.start(listOf(host))
        controller.setInitialPortrait(host.id, "portrait")
        controller.updateName("Nova")
        controller.submit()

        assertEquals(BuddyCreateProblem.OFFLINE, controller.state.issue)
        assertFalse(controller.state.frozen)
        assertEquals("request_id_000001", controller.state.pending?.requestId)
        val firstInput = gateway.applies.single().input
        assertEquals("action-2", gateway.applies.single().panel.action!!.id)
        assertEquals(1, generated)

        // Retrying without edits reuses fields/requestId but fetches a fresh bound action.
        controller.submit()
        assertEquals(2, gateway.applies.size)
        val retried = gateway.applies.last()
        assertEquals("action-3", retried.panel.action!!.id)
        assertEquals(firstInput, retried.input)
        assertEquals("request_id_000001", retried.input["requestId"])
        assertEquals(1, generated)

        // Editing after a definite offline failure starts a fresh operation/new requestId.
        controller.updateName("Nova Edited")
        assertNull(controller.state.pending)
        assertEquals("Nova Edited", controller.state.values.name)
        fail = false
        controller.submit()
        assertEquals(3, gateway.applies.size)
        val edited = gateway.applies.last()
        assertEquals("action-4", edited.panel.action!!.id)
        assertEquals("request_id_000002", edited.input["requestId"])
        assertEquals("Nova Edited", edited.input["name"])
        assertEquals(2, generated)
        assertEquals("bot_created", controller.state.success?.navigateId)
    }

    @Test fun unconfirmedAndUnknownReceiptsFreezeInputAndRetrySameRequestAndFreshAction() = runTest {
        val host = pc()
        val failures: List<() -> BuddyReceipt> = listOf(
            { throw BuddyPageIssue("UNCONFIRMED", "unknown") },
            { throw RuntimeException("socket reset") },
            { BuddyReceipt(null, null) }
        )
        for (failure in failures) {
            val gateway = FakeGateway(listOf(host)) { _, call -> loaded(page(actionId = "action-$call")) }
            var generated = 0
            val controller = BuddyCreateController(gateway, ::validBuddyChain) {
                generated++
                "request_id_123456"
            }
            gateway.applyHandler = { failure() }
            controller.start(listOf(host))
            controller.setInitialPortrait(host.id, "portrait")
            controller.updateName("Nova")
            controller.submit()

            assertEquals(BuddyCreateProblem.UNCONFIRMED, controller.state.issue)
            assertTrue(controller.state.frozen)
            assertNotNull(controller.state.pending)
            val first = gateway.applies.single().input
            assertEquals("request_id_123456", first["requestId"])
            assertEquals("action-2", gateway.applies.single().panel.action!!.id)

            controller.updateName("Ignored")
            controller.updateAvatar("Ignored")
            controller.updateModelChain(followsDefault = false, modelChain = otherChain)
            assertEquals("Nova", controller.state.values.name)
            assertEquals("portrait", controller.state.values.avatar)
            assertTrue(controller.state.values.followsDefault)
            assertEquals(1, generated)

            gateway.applyHandler = { call ->
                assertEquals("action-3", call.panel.action!!.id)
                assertEquals(first, call.input)
                BuddyReceipt("bot_created", null)
            }
            controller.submit()

            assertEquals(2, gateway.applies.size)
            assertEquals(3, gateway.loads.size)
            assertEquals(1, generated)
            assertEquals("bot_created", controller.state.success?.navigateId)
            assertNull(controller.state.pending)
            assertFalse(controller.state.frozen)
        }
    }

    @Test fun switchingHostsRequiresDiscardWhenDirtyAndResetsDraftAfterConfirmation() = runTest {
        val a = pc(id = "mac-a", name = "A")
        val b = pc(id = "mac-b", name = "B")
        val gateway = FakeGateway(listOf(a, b)) { target, call ->
            loaded(page(actionId = "${target.id}-action-$call"))
        }
        val controller = BuddyCreateController(gateway, ::validBuddyChain) { "request_id_123456" }
        controller.start(listOf(a, b))
        controller.setInitialPortrait(a.id, "portrait-a")
        controller.updateName("Draft")
        assertTrue(controller.isDirty())

        assertFalse(controller.switchDevice(b, discard = false))
        assertEquals(a, controller.state.selectedHost)
        assertEquals("Draft", controller.state.values.name)

        assertTrue(controller.switchDevice(b, discard = true))
        assertEquals(b, controller.state.selectedHost)
        assertEquals("", controller.state.values.name)
        assertEquals("", controller.state.values.avatar)
        assertFalse(controller.isDirty())
        assertEquals("mac-b-action-2", controller.state.form!!.action.id)

        controller.updateName("Locked")
        controller.updateAvatar("portrait")
        gateway.applyHandler = { throw BuddyPageIssue("UNCONFIRMED", "unknown") }
        controller.submit()
        assertTrue(controller.state.frozen)
        assertFalse(controller.switchDevice(a, discard = true))
    }

    @Test fun errorClassificationIsConservativeForUnknownWriteFailures() {
        assertEquals(BuddyCreateProblem.NAME_TAKEN, classifyBuddyCreateSubmitCode("already_exists").problem)
        assertTrue(classifyBuddyCreateSubmitCode("ALREADY_EXISTS").nameTaken)
        assertTrue(classifyBuddyCreateSubmitCode("ALREADY_EXISTS").clearPending)
        assertEquals(BuddyCreateProblem.INVALID_PARAMS, classifyBuddyCreateSubmitCode("INVALID_PARAMS").problem)
        assertEquals(BuddyCreateProblem.CHANGED, classifyBuddyCreateSubmitCode("PRECONDITION_FAILED").problem)
        assertEquals(BuddyCreateProblem.UNSUPPORTED, classifyBuddyCreateSubmitCode("UNSUPPORTED").problem)
        val offline = classifyBuddyCreateSubmitCode("OFFLINE")
        assertEquals(BuddyCreateProblem.OFFLINE, offline.problem)
        assertFalse(offline.clearPending)
        assertFalse(offline.freeze)
        for (code in listOf("UNCONFIRMED", "SOMETHING_NEW", null, "")) {
            val result = classifyBuddyCreateSubmitCode(code)
            assertEquals(BuddyCreateProblem.UNCONFIRMED, result.problem)
            assertFalse(result.clearPending)
            assertTrue(result.freeze)
        }
        assertEquals(BuddyCreateProblem.UNSUPPORTED, classifyBuddyCreateReadCode("UNSUPPORTED"))
        assertEquals(BuddyCreateProblem.OFFLINE, classifyBuddyCreateReadCode("OFFLINE"))
        assertEquals(BuddyCreateProblem.LOAD_FAILED, classifyBuddyCreateReadCode("INVALID_PARAMS"))
        assertEquals(BuddyCreateProblem.LOAD_FAILED, classifyBuddyCreateReadCode(null))
    }

    @Test fun createdBuddyMatchingUsesOnlyExactIdAndHostForCloudOrLocalRoster() {
        val host = pc(id = "host-a")
        val other = pc(id = "host-b")
        val actor = CompanionActor(
            id = "actor-a", externalId = "bot_created", name = "Nova", homeDeviceId = "host-a"
        )
        assertEquals(
            BuddyCreatedMatch.Cloud(actor),
            findCreatedBuddyMatch("bot_created", host.id, listOf(actor), emptyMap())
        )
        assertNull(findCreatedBuddyMatch("bot_created", other.id, listOf(actor), emptyMap()))
        assertNull(findCreatedBuddyMatch("bot_other", host.id, listOf(actor), emptyMap()))
        assertNull(findCreatedBuddyMatch("bot_created", host.id, listOf(actor, actor.copy(id = "actor-b")), emptyMap()))

        val local = Buddy(id = "bot_local", name = "Local", detail = "", sessionId = "session-local")
        val localMap = mapOf(host to listOf(local))
        assertEquals(
            BuddyCreatedMatch.Local(host, local),
            findCreatedBuddyMatch("bot_local", host.id, emptyList(), localMap)
        )
        assertNull(findCreatedBuddyMatch("bot_local", other.id, emptyList(), localMap))
        assertNull(findCreatedBuddyMatch("bot_local", host.id, emptyList(), mapOf(host to listOf(local.copy(sessionId = " ")))))
        assertNull(findCreatedBuddyMatch("bot_other", host.id, emptyList(), localMap))
        assertNull(findCreatedBuddyMatch("", host.id, emptyList(), localMap))

        // Cloud match wins when both indexes contain the created id on that host.
        val cloudLocal = Buddy(id = "bot_created", name = "Nova", detail = "", sessionId = "session-local")
        assertEquals(
            BuddyCreatedMatch.Cloud(actor),
            findCreatedBuddyMatch(
                "bot_created", host.id, listOf(actor), mapOf(host to listOf(cloudLocal))
            )
        )
    }

    @Test fun lifecycleFlagsResetAndOpeningStateSurviveOnlyForCurrentSuccess() = runTest {
        val host = pc()
        val gateway = FakeGateway(listOf(host)) { _, call -> loaded(page(actionId = "action-$call")) }
        val controller = BuddyCreateController(gateway, ::validBuddyChain) { "request_id_123456" }
        controller.markOpenFailed()
        controller.markOpening()
        assertFalse(controller.state.openFailed)
        assertFalse(controller.state.opening)

        controller.start(listOf(host))
        controller.setInitialPortrait(host.id, "portrait")
        controller.updateName("Nova")
        controller.submit()
        controller.markOpening()
        assertTrue(controller.state.opening)
        controller.markOpenFailed()
        assertFalse(controller.state.opening)
        assertTrue(controller.state.openFailed)
        controller.clearOpenFailed()
        assertFalse(controller.state.openFailed)
        assertEquals("bot_created", controller.state.success?.navigateId)
        controller.closeSuccess()
        assertNull(controller.state.success)
    }
}
