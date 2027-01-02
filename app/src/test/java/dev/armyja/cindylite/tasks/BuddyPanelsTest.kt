package dev.armyja.cindylite.tasks

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class BuddyPanelsTest {
    @Test fun creationCallsCannotTargetAnExistingBuddyOrAnotherResource() {
        val get = "maker:remote-resources:get"
        val invoke = "maker:remote-resources:invoke"
        val ref = JSONObject().put("collectionId", "teammates").put("kind", "bot").put("id", "create")
        val request = JSONObject().put("ref", ref)
        val args = JSONArray().put(request)
        assertTrue(allowedCreationResource(get, args))
        assertFalse(allowedCreationResource(invoke, args))
        request.put("resourceRef", ref).put("collectionId", "teammates")
        assertTrue(allowedCreationResource(invoke, args))
        ref.put("id", "existing")
        assertFalse(allowedCreationResource(get, args))
        assertFalse(allowedCreationResource(invoke, args))
        ref.put("id", "create").put("kind", "other")
        assertFalse(allowedCreationResource(invoke, args))
        ref.put("kind", "bot")
        request.put("collectionId", "other")
        assertFalse(allowedCreationResource(invoke, args))
        assertFalse(allowedCreationResource(get, args.put(request)))
        assertFalse(allowedCreationResource("maker:remote-resources:unknown", JSONArray()))
        assertFalse(allowedCreationResource("maker:send", JSONArray()))
        assertTrue(allowedCreationResource("maker:list-plugin-engines", JSONArray()))
        val list = "maker:remote-resources:list"
        assertTrue(allowedCreationResource(list, JSONArray().put(JSONObject().put("collectionId", "teammates"))))
        assertFalse(allowedCreationResource(list, JSONArray().put(JSONObject().put("collectionId", "other"))))
    }
}
