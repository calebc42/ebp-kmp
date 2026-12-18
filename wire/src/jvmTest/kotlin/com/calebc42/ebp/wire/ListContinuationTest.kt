// SPDX-License-Identifier: GPL-3.0-or-later
package com.calebc42.ebp.wire

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertThrows
import org.junit.Assert.assertEquals
import org.junit.Test

class ListContinuationTest {
    private val node = Json.parseToJsonElement("""{"t":"lazy_column","children":[],"on_end_reached":{"action":"document.next","args":{"cursor":"next"},"when_offline":"drop"}}""") as JsonObject
    private val types = setOf("lazy_column")
    private fun members(vararg hooks: String) = ProfileMemberSupport(
        universal = emptySet(), nodes = mapOf("lazy_column" to (setOf("children") + hooks)),
        semantics = emptySet(), surface = emptySet(),
    )

    @Test fun legacyAndConstrainedProfilesDoNotImplicitlyAdvertiseEdges() {
        assertThrows(ContentInvalid::class.java) {
            SpecValidator.validateSurfaceSpec(node, advertisedTypes = types)
        }
        assertThrows(ContentInvalid::class.java) {
            SpecValidator.validateSurfaceSpec(node, advertisedTypes = types, advertisedMembers = members())
        }
    }

    @Test fun explicitlyAdvertisedActionIsAdmitted() {
        SpecValidator.validateSurfaceSpec(node, advertisedTypes = types,
            advertisedMembers = members("on_end_reached"))
    }
    @Test fun surfaceStoreThreadsExplicitMembersThroughUpdatesAndRestoration() {
        val backing = MemorySurfaceBacking()
        val admission = AppSurfaceAdmission(nodeTypes = types, memberSupport = members("on_end_reached"))
        fun store() = SurfaceStore(16, 1024, backing = backing, appAdmissionProvider = { admission })
        val first = store()
        assertEquals("applied", first.update("app:reader", 1, node, node, null, null).status)
        val restored = store()
        assertEquals(1L, restored.revisionOf("app:reader"))
        assertEquals(node, restored.spec("app:reader"))
        assertEquals("applied", restored.update("app:reader", 2, node, node, null, null).status)
    }

    @Test fun staticStoreAdmissionUsesTheConfiguredAppMemberMap() {
        val store = SurfaceStore(16, 1024, appNodeTypes = types,
            appMembers = members("on_end_reached"))
        assertEquals("applied", store.update("app:reader", 1, node, null, null, null).status)
    }

}
