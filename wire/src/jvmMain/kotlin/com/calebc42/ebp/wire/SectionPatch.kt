// SPDX-License-Identifier: GPL-3.0-or-later
package com.calebc42.ebp.wire

import kotlinx.serialization.json.*

/** SPEC 13.9: immutable replacements in authored node positions only.
 * Resolution uses the base tree, so targets cannot create other targets.
 * Whole-document validation remains the ordinary surface admission's job.
 */
object SectionPatch {
    private val opaque = setOf("args", "meta", "value", "bind", "semantics", "template") + ACTION_HOOK_KEYS

    fun apply(spec: JsonObject, replacements: JsonArray): JsonObject {
        if (replacements.isEmpty() || replacements.size > 1000)
            throw ContentInvalid("replacements", "requires 1..1000 replacements")
        val nodes = linkedMapOf<String, JsonObject>()
        replacements.forEachIndexed { index, raw ->
            val path = "replacements[$index]"
            val op = raw as? JsonObject ?: throw ContentInvalid(path, "must be an object")
            if (op.keys != setOf("id", "node")) throw ContentInvalid(path, "requires exactly id and node")
            val id = op.stringOrNull("id") ?: throw ContentInvalid("$path.id", "must be an identifier")
            if (!Regex("[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}").matches(id))
                throw ContentInvalid("$path.id", "must be an identifier")
            val node = op.objOrNull("node") ?: throw ContentInvalid("$path.node", "must be a Node")
            if (node.stringOrNull("id") != id || node.stringOrNull("t") == null)
                throw ContentInvalid("$path.node", "replacement must retain target id and be a Node")
            if (nodes.put(id, node) != null) throw ContentInvalid("$path.id", "duplicate target")
        }
        val found = mutableSetOf<String>()
        fun walk(value: JsonElement, ancestorTarget: Boolean = false): JsonElement = when (value) {
            is JsonArray -> {
                val next = value.map { walk(it, ancestorTarget) }
                if (next.indices.all { next[it] === value[it] }) value else JsonArray(next)
            }
            is JsonObject -> {
                val id = if (value.stringOrNull("t") != null) value.stringOrNull("id") else null
                val target = id != null && id in nodes
                if (target && (ancestorTarget || !found.add(id!!)))
                    throw ContentInvalid("replacements", "overlapping or ambiguous targets")
                val next = value.mapValues { (key, child) ->
                    if (key in opaque) child else walk(child, ancestorTarget || target)
                }
                if (target) nodes.getValue(id!!)
                else if (next.all { (k, v) -> v === value[k] }) value else JsonObject(next)
            }
            else -> value
        }
        val result = walk(spec) as JsonObject
        if (found != nodes.keys) throw ContentInvalid("replacements", "target does not name an authored Node")
        return result
    }
}
