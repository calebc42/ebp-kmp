// SPDX-License-Identifier: GPL-3.0-or-later
package com.calebc42.ebp.wire

import java.io.File
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class SectionPatchTest {
    private fun obj(s: String) = Json.parseToJsonElement(s) as JsonObject
    private val original = obj("""{"t":"column","children":[{"t":"text","id":"body","text":"before"},{"t":"text_input","id":"draft","value":"seed"}]}""")
    private fun replacements(text: String) = JsonArray(listOf(buildJsonObject {
        put("id", "body"); putJsonObject("node") { put("t", "text"); put("id", "body"); put("text", text) }
    }))

    @Test fun sharedGoldenVectors() {
        val file = File(System.getProperty("ebp.dir")).resolve("goldens/sections.golden")
        for (line in file.readLines().filter { it.isNotBlank() }) {
            val v = obj(line.substringAfter(' '))
            val expect = v.reqObj("expect")
            val result = runCatching { SectionPatch.apply(v.reqObj("spec"), v.reqArr("replacements")) }
            if ("spec" in expect) assertEquals(line, expect["spec"], result.getOrThrow())
            else {
                assertTrue(line, result.exceptionOrNull() is ContentInvalid)
                assertEquals(line, expect.reqString("reject"), (result.exceptionOrNull() as ContentInvalid).path)
            }
        }
    }

    private class Backing : AtomicSurfaceBacking {
        var state = SurfaceState(emptyList(), emptyList())
        var fail = false
        override fun load() = state
        override fun replaceRecords(records: List<PersistedRecord>) {
            if (fail) throw java.io.IOException("test commit failure")
            state = state.copy(records = records)
        }
        override fun replaceDrafts(drafts: List<PersistedDraft>) { state = state.copy(drafts = drafts) }
        override fun replaceState(records: List<PersistedRecord>, drafts: List<PersistedDraft>) {
            if (fail) throw java.io.IOException("test commit failure")
            state = SurfaceState(records, drafts)
        }
    }
    private inner class Harness(advertise: Boolean = true) {
        val out = mutableListOf<JsonObject>()
        val backing = Backing()
        val store = SurfaceStore(16, 1024, backing = backing)
        val engine = CompanionEngine(CompanionConfig(
            serverName = "test", serverVersion = "1", pairings = mapOf(katPid to katToken),
            supportedCapabilities = setOf("data.model"),
            surfaceProfiles = buildJsonObject { putJsonObject("app") {
                put("node_types", JsonArray(listOf("text", "column", "text_input").map(::JsonPrimitive)))
                put("builtins", JsonArray(emptyList()))
                put("features", JsonArray(if (advertise) listOf(JsonPrimitive("surface.patch")) else emptyList()))
                put("extensions", JsonArray(emptyList()))
            } }, limits = testLimits(), nonceSource = { katSn },
        ), store) { bytes -> FrameDecoder().let { d -> d.feed(bytes).forEach(out::add); d.finish() } }
        init {
            send("h1", "session.hello", EbpAuth.helloParams("test", "1", katPid, katCn, listOf("data.model")))
            send("h2", "auth.response", EbpAuth.authParams(katPid, katCn, katSn, katToken))
        }
        fun send(id: String, method: String, params: JsonObject): JsonObject {
            engine.feed(frame(request(id, method, params))); return out.last()
        }
        fun seed() = send("seed", "surface.update", buildJsonObject {
            put("surface", "app:test"); put("revision", 1); put("spec", original)
            put("stale_spec", obj("""{"t":"text","text":"offline"}""")); put("stale_after_s", 60)
            put("data", obj("""{"kept":true}"""))
        })
        fun patch(revision: Int = 2, base: Int = 1, ops: JsonArray = replacements("after")) =
            send("patch", "surface.patch", buildJsonObject {
                put("surface", "app:test"); put("revision", revision); put("base_revision", base); put("replacements", ops)
            })
    }

    @Test fun patchPersistsCompleteSnapshotAndRestoresIt() {
        val h = Harness(); assertEquals("applied", h.seed().reqObj("result").reqString("status"))
        val untouched = h.store.spec("app:test")!!.reqArr("children")[1]
        assertEquals("applied", h.patch().reqObj("result").reqString("status"))
        assertSame(untouched, h.store.spec("app:test")!!.reqArr("children")[1])
        val persisted = h.backing.state.records.single()
        assertEquals(60L, persisted.staleAfterSeconds)
        assertNotNull(persisted.staleSpec)
        assertEquals(obj("""{"kept":true}"""), persisted.data)
        val restored = SurfaceStore(16, 1024, backing = h.backing)
        assertEquals(h.store.spec("app:test"), restored.spec("app:test"))
        assertEquals(2L, restored.revisionOf("app:test"))
        assertEquals("stale", h.patch().reqObj("result").reqString("status"))
    }

    @Test fun invalidBaseDuplicateIdsAndFailedCommitChangeNothing() {
        val h = Harness(); h.seed()
        assertEquals(1201L, h.patch(base = 0).reqObj("error").reqLong("code"))
        val invalid = JsonArray(listOf(obj("""{"id":"body","node":{"t":"column","id":"body","children":[{"t":"text","id":"draft","text":"collision"}]}}""")))
        assertEquals(1201L, h.patch(ops = invalid).reqObj("error").reqLong("code"))
        assertEquals(original, h.store.spec("app:test"))
        assertEquals(1L, h.store.revisionOf("app:test"))
        h.backing.fail = true
        assertEquals(-32603L, h.patch().reqObj("error").reqLong("code"))
        assertEquals(original, h.store.spec("app:test"))
        assertEquals(1L, h.backing.state.records.single().revision)
        h.backing.fail = false
        assertEquals("applied", h.patch().reqObj("result").reqString("status"))
    }

    @Test fun patchesCannotAccumulateAnOversizedSnapshot() {
        val h = Harness()
        val seed = obj("""{"t":"column","children":[{"t":"text","id":"body","text":"short"},{"t":"text","id":"other","text":"short"}]}""")
        h.send("seed", "surface.update", buildJsonObject {
            put("surface", "app:test"); put("revision", 1); put("spec", seed)
        })
        val large = "x".repeat(2_100_000)
        assertEquals("applied", h.patch(ops = replacements(large)).reqObj("result").reqString("status"))
        val second = JsonArray(listOf(buildJsonObject {
            put("id", "other"); putJsonObject("node") { put("t", "text"); put("id", "other"); put("text", large) }
        }))
        assertEquals(1201L, h.patch(3, 2, second).reqObj("error").reqLong("code"))
        assertEquals(2L, h.store.revisionOf("app:test"))
    }

    @Test fun featureAndPresentSnapshotAreRequired() {
        val legacy = Harness(false); legacy.seed()
        assertEquals(-32601L, legacy.patch().reqObj("error").reqLong("code"))
        val empty = Harness()
        assertEquals(1201L, empty.patch().reqObj("error").reqLong("code"))
    }
}
