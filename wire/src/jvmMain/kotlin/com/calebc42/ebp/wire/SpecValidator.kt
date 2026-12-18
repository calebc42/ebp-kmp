// SPDX-License-Identifier: GPL-3.0-or-later
// SurfaceSpec validation (SPEC 16-17 receiver duties): the whole document
// validates before any persistent or visible state changes (SPEC 13.2).
// Rejection carries the failing object path for error.data.path.
//
// What rejects (SPEC 16.1): a malformed node, missing or wrong-typed
// required member, invalid action descriptor, duplicate authored ID, an
// authored password seed, an authored single_line value containing U+000A
// (SPEC 17.4), or a resource-limit violation (SPEC 4.5: node count,
// per-node children, capture_fields). What does NOT reject: unknown node
// types (SPEC 16.2 degrade) and unknown optional fields (SPEC 16.3) —
// those are the receiver's tolerance duties.
package com.calebc42.ebp.wire

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

class ContentInvalid(val path: String, val reason: String) :
    Exception("$reason at $path")

/**
 * org.json's `opt(k) !in SET_OF_STRINGS` membership test, which decided that
 * a non-string value was simply not a member. Preserved: a number, an object,
 * or JSON null in an enum position is not one of the listed spellings.
 * (JsonAccess carries the readers; this is a validator idiom over them.)
 */
private fun JsonElement?.isOneOf(allowed: Set<String>): Boolean {
    val s = this?.asStringOrNull()
    return s != null && s in allowed
}

private val IDENTIFIER = Regex("[A-Za-z0-9][A-Za-z0-9._:/-]*")
private val APP_SURFACE_ID = Regex("(app|companion):[A-Za-z0-9][A-Za-z0-9._:/-]*")

// SPEC 17.5: month_grid calendar formats (zero-padded, so string order is
// chronological order for the min/max bound check).
private val YYYY_MM = Regex("\\d{4}-(0[1-9]|1[0-2])")
private val YYYY_MM_DD = Regex("\\d{4}-(0[1-9]|1[0-2])-(0[1-9]|[12]\\d|3[01])")

// SPEC 17.7: a ToolbarItem carries exactly one primary operation.
private val TOOLBAR_OPS = setOf("snippet", "on_tap", "menu", "command", "line")
// SPEC 17.7 (amendment #61): the ${input:...} placeholder — at most one per snippet.
private val INPUT_TOKEN = Regex("""\$\{input:""")
private val TOOLBAR_PLACEMENTS = setOf("cursor", "line-start", "block")
private val TOOLBAR_BARS = setOf("top", "bottom")
private val TOOLBAR_CONTEXTS = setOf("heading", "list", "outline", "table", "selection")

// SPEC 17.5: the closed canvas-op shapes — required members per known op.
// An UNKNOWN op is skipped at render, never rejected (SPEC 17.5).
private val CANVAS_OPS: Map<String, List<String>> = mapOf(
    "line" to listOf("x1", "y1", "x2", "y2"),
    "rect" to listOf("x", "y", "width", "height"),
    "circle" to listOf("cx", "cy", "radius"),
    "path" to listOf("points"),
    "text" to listOf("x", "y", "text"),
)

// SPEC 14.3: the members each value-producing hook injects into a copy of
// `args`. A remote descriptor on such a hook MUST NOT author a conflicting
// member — that makes the containing surface invalid.
private val INJECTED_MEMBERS: Map<String, Set<String>> = mapOf(
    "on_change" to setOf("value"),
    "on_submit" to setOf("value"),
    "on_save" to setOf("value"),
    "on_enter" to setOf("value"),
    "on_pick" to setOf("value"),
    "on_day_tap" to setOf("value"),
    "on_month_change" to setOf("value"),
    "on_point_tap" to setOf("value", "index"),
    "on_reorder" to setOf("from", "to", "order"),
    "on_add_row" to setOf("index"),
    "on_add_col" to setOf("index"),
    "swipe_start.on_trigger" to setOf("direction"),
    "swipe_end.on_trigger" to setOf("direction"),
)

// SPEC 14.1 (amendment #168): the object-form confirm face's closed member
// set — text is the confirmation itself, the rest author the dialog.
private val CONFIRM_MEMBERS =
    setOf("text", "title", "icon", "confirm_label", "dismiss_label")

/** Builtins whose meaning does not require a surface node, view, or dialog. */
private val CONTEXTLESS_BUILTINS = setOf(
    "surface.open",
    "clipboard.copy",
    "share.send",
    "uri.open",
    "companion.settings.open",
    "trigger.fire",
)

/** Amendment #208: `uri.open` — an absolute URI of at most 2048 octets in
 * the closed `uri.scheme` set, with no user information. */
internal fun validUriOpenTarget(uri: String): Boolean {
    if (uri.toByteArray(Charsets.UTF_8).size > 2048) return false
    val colon = uri.indexOf(':')
    if (colon <= 0) return false
    val scheme = uri.substring(0, colon)
    if (!scheme.first().isLetter() ||
        !scheme.all { it.isLetterOrDigit() || it == '+' || it == '.' || it == '-' }) return false
    if (scheme.lowercase() !in ENUMS.getValue("uri.scheme")) return false
    val rest = uri.substring(colon + 1)
    if (rest.startsWith("//")) {
        val authority = rest.substring(2).substringBefore('/').substringBefore('?').substringBefore('#')
        if ('@' in authority) return false
    }
    return true
}

/** Contract-defined application-data members. Objects below these names are
 * values, not node positions, even when application data happens to contain
 * a member named `t`. This matches the sender/reference-validator walker. */
private val OPAQUE_NODE_WALK_MEMBERS = setOf("args", "meta", "value")

object SpecValidator {
    /** Members a submenu row (amendment #203) may not carry. */
    private val SUBMENU_ROW_FORBIDDEN =
        listOf("on_tap", "checked", "checked_icon", "unchecked_icon", "trailing_icon", "trailing_text")

    private data class CaptureRef(
        val path: String,
        val names: List<String>,
        val descriptor: JsonObject,
        val hook: String,
        val ownerId: String?,
    )

    private data class SemanticCollectionBounds(
        val rows: Long,
        val columns: Long,
    )


    /**
     * One traversal's mutable state. `captureRefs` defers `capture_fields`
     * resolution until the whole document is walked, because a named node
     * may appear after the descriptor that captures it (SPEC 14.1).
     */
    private class Ctx(
        val maxCaptureFields: Long,
        val maxChartPoints: Long,
        val maxCanvasOps: Long,
        val maxRichSpans: Long,
        val maxTableCells: Long,
        // SPEC 17.1: a node type absent from the TARGET profile's advertised
        // node_types is treated as unsupported (§16.2 degrade), even though it
        // is a known contract type. null = allow all (unit tests / golden corpus).
        val advertisedTypes: Set<String>?,
        // SPEC 14.2 (LD-17): a builtin absent from the target's advertised
        // builtins is an INVALID CONTEXT — unlike a node type it does not
        // degrade, it rejects the containing document. null = allow all.
        val advertisedBuiltins: Set<String>? = null,
        // SPEC 22.4: member-gating features for this target. null preserves
        // the allow-all convention used by unit fixtures without a profile.
        val advertisedFeatures: Set<String>? = null,
        val advertisedMembers: ProfileMemberSupport? = null,
        // Renderer-owned optional schemas are supplied by the endpoint's
        // composition root. The EBP contract and wire module register none.
        val nodeVocabulary: NodeVocabulary,
        val maxNodes: Int = WireLimits.MAX_NODES_PER_SNAPSHOT,
        val maxNodeDepth: Int = WireLimits.MAX_NODE_DEPTH,
        val maxLazyItems: Int = WireLimits.MAX_CHILDREN_PER_NODE,
        // SPEC 14.1: `wake` is valid only in a document received during a
        // session that actually granted offline.wake. Configuration alone is
        // insufficient authority for a newly received descriptor.
        val offlineWakeGranted: Boolean = false,
    ) {
        val ids = mutableSetOf<String>()
        val statefuls = mutableMapOf<String, JsonObject>()
        val captureRefs = mutableListOf<CaptureRef>()
        // variant.switch descriptors may precede their host in the tree
        // (a scaffold top bar normally precedes its body), so resolve them
        // only after the complete atomic document has been walked.
        val variantRefs = mutableListOf<Triple<String, String, String?>>()
        // SPEC 16.5.1: collection_item binds to the nearest authored
        // collection ancestor. The stack follows the ordinary Node walk,
        // including named slots and every retained variant branch.
        val semanticCollections = mutableListOf<SemanticCollectionBounds>()
        // Extension semantic validators run only after this complete
        // structural traversal and its deferred core references succeed.
        val activeExtensions = mutableSetOf<String>()
        var nodeCount = 0
        // SPEC 4.5: max_rich_spans / max_table_cells are AGGREGATE counts
        // across one SurfaceSpec or dialog document, like max_chart_points.
        var richSpans = 0L
        var tableCells = 0L
        // SPEC 4.5/16.1 (amendment #108): node nesting depth.
        var nodeDepth = 0
    }

    /**
     * Validate a remote ActionDescriptor that is persisted outside a surface,
     * such as a launcher shortcut. There is no node tree from which to capture
     * fields, and [injectedMembers] are supplied by the platform occurrence.
     */
    fun validateContextlessRemoteAction(
        descriptor: JsonObject,
        path: String,
        injectedMembers: Set<String> = emptySet(),
        offlineWakeGranted: Boolean = false,
        allowOpenSurface: Boolean = false,
    ) {
        if ("action" !in descriptor || "builtin" in descriptor)
            throw ContentInvalid(path, "must be a remote ActionDescriptor")
        validateContextlessAction(
            descriptor,
            path,
            injectedMembers,
            offlineWakeGranted = offlineWakeGranted,
            allowOpenSurface = allowOpenSurface,
        )
    }

    /**
     * Validate an ActionDescriptor persisted in a context-less platform slot,
     * such as a Quick Settings tile. Builtins that need a node, view, or
     * dialog are invalid even if another profile advertises them.
     */
    fun validateContextlessAction(
        descriptor: JsonObject,
        path: String,
        injectedMembers: Set<String> = emptySet(),
        advertisedBuiltins: Set<String>? = null,
        advertisedFeatures: Set<String>? = null,
        offlineWakeGranted: Boolean = false,
        allowOpenSurface: Boolean = false,
    ) {
        if ("capture_fields" in descriptor)
            throw ContentInvalid("$path.capture_fields", "not available without a surface")
        // SPEC 14.1: open_surface is interpreted only after an action from an
        // admitted app target passes occurrence sizing and durable admission.
        // A persisted platform slot has no app target or admitted revision.
        if ("open_surface" in descriptor && !allowOpenSurface)
            throw ContentInvalid("$path.open_surface", "not available without an app surface")
        descriptor.objOrNull("args")?.let { args ->
            for (member in injectedMembers) if (member in args)
                throw ContentInvalid("$path.args.$member", "conflicts with injected value")
        }
        descriptor.stringOrNull("builtin")?.let { builtin ->
            if (builtin !in CONTEXTLESS_BUILTINS)
                throw ContentInvalid("$path.builtin", "builtin requires a surface or dialog")
        }
        val ctx = Ctx(
            maxCaptureFields = 0,
            maxChartPoints = Long.MAX_VALUE,
            maxCanvasOps = Long.MAX_VALUE,
            maxRichSpans = Long.MAX_VALUE,
            maxTableCells = Long.MAX_VALUE,
            advertisedTypes = null,
            advertisedBuiltins = advertisedBuiltins,
            advertisedFeatures = if (allowOpenSurface)
                (advertisedFeatures ?: emptySet()) + "action.open_surface"
            else advertisedFeatures,
            nodeVocabulary = EBP_NODE_VOCABULARY,
            offlineWakeGranted = offlineWakeGranted,
        )
        validateAction(descriptor, path, "contextless", ctx)
    }

    /** Validate the exact SPEC 13.4 `tile:*` SurfaceSpec variant. */
    fun validateTileSpec(
        spec: JsonElement?,
        path: String = "spec",
        advertisedBuiltins: Set<String>? = null,
        advertisedFeatures: Set<String>? = null,
        offlineWakeGranted: Boolean = false,
    ) {
        val tile = spec as? JsonObject
            ?: throw ContentInvalid(path, "must be an object")
        val allowed = setOf("label", "icon", "subtitle", "active", "on_tap")
        for (member in tile.keys) if (member !in allowed)
            throw ContentInvalid("$path.$member", "unknown tile member")
        if (tile.stringOrNull("label") == null)
            throw ContentInvalid("$path.label", "must be a string")
        if ("subtitle" in tile && tile.stringOrNull("subtitle") == null)
            throw ContentInvalid("$path.subtitle", "must be a string")
        if ("active" in tile && tile.boolOrNull("active") == null)
            throw ContentInvalid("$path.active", "must be a boolean")
        if ("icon" in tile) {
            val icon = tile.stringOrNull("icon")
            if (icon == null || !IDENTIFIER.matches(icon) ||
                icon.toByteArray(Charsets.UTF_8).size > WireLimits.MAX_IDENTIFIER_OCTETS) {
                throw ContentInvalid("$path.icon", "must be an identifier")
            }
        }
        if ("on_tap" in tile) {
            val action = tile.objOrNull("on_tap")
                ?: throw ContentInvalid("$path.on_tap", "must be an ActionDescriptor")
            validateContextlessAction(
                action,
                "$path.on_tap",
                injectedMembers = setOf("tile"),
                advertisedBuiltins = advertisedBuiltins,
                advertisedFeatures = advertisedFeatures,
                offlineWakeGranted = offlineWakeGranted,
            )
        }
    }

    /** Validate one SurfaceSpec; returns the stateful nodes by ID. The chart/
     * canvas count limits default high so unit tests and the golden corpus
     * pass; the engine passes the profile's real §4.5 values. */
    fun validateSurfaceSpec(
        spec: JsonElement?,
        path: String = "spec",
        maxCaptureFields: Long = 64,
        maxChartPoints: Long = Long.MAX_VALUE,
        maxCanvasOps: Long = Long.MAX_VALUE,
        maxRichSpans: Long = Long.MAX_VALUE,
        maxTableCells: Long = Long.MAX_VALUE,
        advertisedTypes: Set<String>? = null,
        advertisedBuiltins: Set<String>? = null,
        advertisedFeatures: Set<String>? = null,
        nodeVocabulary: NodeVocabulary = EBP_NODE_VOCABULARY,
        advertisedMembers: ProfileMemberSupport? = null,
        maxNodes: Int = WireLimits.MAX_NODES_PER_SNAPSHOT,
        maxNodeDepth: Int = WireLimits.MAX_NODE_DEPTH,
        maxLazyItems: Int = WireLimits.MAX_CHILDREN_PER_NODE,
        offlineWakeGranted: Boolean = false,
    ): Map<String, JsonObject> {
        if (spec !is JsonObject) throw ContentInvalid(path, "spec must be an object")
        val ctx = Ctx(
            maxCaptureFields = maxCaptureFields,
            maxChartPoints = maxChartPoints,
            maxCanvasOps = maxCanvasOps,
            maxRichSpans = maxRichSpans,
            maxTableCells = maxTableCells,
            advertisedTypes = advertisedTypes,
            advertisedBuiltins = advertisedBuiltins,
            advertisedFeatures = advertisedFeatures,
            advertisedMembers = advertisedMembers,
            nodeVocabulary = nodeVocabulary,
            maxNodes = maxNodes,
            maxNodeDepth = maxNodeDepth,
            maxLazyItems = maxLazyItems,
            offlineWakeGranted = offlineWakeGranted,
        )
        if ("views" in spec) {
            val views = spec.objOrNull("views")
                ?: throw ContentInvalid("$path.views", "views must be an object")
            if (views.size == 0)
                throw ContentInvalid("$path.views", "views must be non-empty")
            val initial = spec.stringOrNull("initial_view")
            if (initial == null || initial !in views)
                throw ContentInvalid("$path.initial_view", "must name an existing view")
            for ((name, view) in views) {
                if (view !is JsonObject || view.stringOrNull("t") == null)
                    throw ContentInvalid("$path.views.$name", "each view must be a node")
                walkNode(view, "$path.views.$name", ctx)
            }
        } else {
            // SPEC 16.1: a single-view surface root is itself a node.
            if (spec.stringOrNull("t") == null)
                throw ContentInvalid(path, "surface root must be a node or a multi-view object")
            walkNode(spec, path, ctx)
        }
        return finishDocument(ctx, spec, path)
    }

    /** Resolve whole-document references only after every atomic root was walked. */
    private fun finishDocument(
        ctx: Ctx,
        document: JsonObject,
        path: String,
    ): Map<String, JsonObject> {
        // SPEC 14.1: each capture name resolves to exactly one stateful node
        // in the document. IDs are unique across the document (SPEC 16.1),
        // so membership in `statefuls` is the exact resolution test.
        for (ref in ctx.captureRefs) {
            for ((i, name) in ref.names.withIndex()) {
                val captured = ctx.statefuls[name]
                    ?: throw ContentInvalid("${ref.path}.capture_fields[$i]",
                        "must name a stateful node in the document")
                if (captured.stringOrNull("t") == "text_input" &&
                    captured.boolOr("password")) {
                    val ownSubmit = ref.hook == "on_submit" && ref.ownerId == name &&
                        "own-on_submit" in TEXT_INPUT_CONTRACT.password.captureAllowedFrom
                    val dialogSubmit = ref.descriptor.stringOrNull("builtin") ==
                        "dialog.submit" &&
                        "dialog.submit" in TEXT_INPUT_CONTRACT.password.captureAllowedFrom
                    if (!ownSubmit && !dialogSubmit)
                        throw ContentInvalid("${ref.path}.capture_fields[$i]",
                            "password may be captured only by its own on_submit or dialog.submit")
                    if ("action" in ref.descriptor) {
                        val policy = if ("when_offline" in ref.descriptor)
                            ref.descriptor.stringOrNull("when_offline") else OFFLINE_DEFAULT
                        if (policy != TEXT_INPUT_CONTRACT.password.remotePolicy)
                            throw ContentInvalid("${ref.path}.when_offline",
                                "password capture must use drop")
                        for (member in
                            TEXT_INPUT_CONTRACT.password.forbiddenDescriptorMembers) {
                            if (member in ref.descriptor)
                                throw ContentInvalid("${ref.path}.$member",
                                    "invalid for a password capture")
                        }
                    }
                }
            }
        }
        for ((refPath, id, requested) in ctx.variantRefs) {
            val host = ctx.statefuls[id]
            if (host?.stringOrNull("t") != "variant_host")
                throw ContentInvalid("$refPath.id",
                    "must name a variant_host in the document")
            if (requested != null && requested !in variantValues(host))
                throw ContentInvalid("$refPath.value",
                    "must name a variant of the referenced host")
        }
        // Renderer-owned semantic passes see only a structurally admitted
        // document and still run before SurfaceStore can mutate or persist.
        // Stable extension order keeps diagnostics deterministic when more
        // than one installed extension participates in a document.
        for (extension in ctx.activeExtensions.sorted()) {
            ctx.nodeVocabulary.extensionSemanticValidators[extension]
                ?.validate(document, path)
        }
        return ctx.statefuls
    }

    /**
     * SPEC 13.2 `reset_input_ids`: distinct, naming non-password stateful
     * nodes in the submitted spec; a synchronized editor never appears.
     */
    fun validateResetIds(resetIds: JsonArray, statefuls: Map<String, JsonObject>): Set<String> {
        val out = mutableSetOf<String>()
        for (i in resetIds.indices) {
            val id = resetIds[i].asStringOrNull()
                ?: throw ContentInvalid("reset_input_ids[$i]", "must be a widget ID")
            if (!out.add(id))
                throw ContentInvalid("reset_input_ids[$i]", "duplicate ID")
            val node = statefuls[id]
                ?: throw ContentInvalid("reset_input_ids[$i]", "not a stateful node in spec")
            if (node.boolOr("password"))
                throw ContentInvalid("reset_input_ids[$i]", "password nodes cannot be reset")
            if (node.reqString("t") == "editor" && "document" in node)
                throw ContentInvalid("reset_input_ids[$i]",
                    "synchronized editor text changes only through Section 19")
        }
        return out
    }

    /** SPEC 13.5: `stale_spec` carries no stateful node and no editor. */
    fun validateStaleSpec(staleSpec: JsonElement?, primaryIsMultiView: Boolean,
                          maxCaptureFields: Long = 64,
                          maxChartPoints: Long = Long.MAX_VALUE,
                          maxCanvasOps: Long = Long.MAX_VALUE,
                          maxRichSpans: Long = Long.MAX_VALUE,
                          maxTableCells: Long = Long.MAX_VALUE,
                          advertisedTypes: Set<String>? = null,
                          advertisedBuiltins: Set<String>? = null,
                          advertisedFeatures: Set<String>? = null,
                          nodeVocabulary: NodeVocabulary = EBP_NODE_VOCABULARY,
                          offlineWakeGranted: Boolean = false,
                          advertisedMembers: ProfileMemberSupport? = null) {
        val statefuls = validateSurfaceSpec(staleSpec, "stale_spec",
            maxCaptureFields, maxChartPoints, maxCanvasOps,
            maxRichSpans, maxTableCells, advertisedTypes, advertisedBuiltins,
            advertisedFeatures, nodeVocabulary,
            offlineWakeGranted = offlineWakeGranted,
            advertisedMembers = advertisedMembers)
        if (statefuls.isNotEmpty())
            throw ContentInvalid("stale_spec", "stateful nodes are prohibited in stale_spec")
        if (("views" in (staleSpec as JsonObject)) != primaryIsMultiView)
            throw ContentInvalid("stale_spec", "must use the same variant as spec")
        if (containsEditor(staleSpec))
            throw ContentInvalid("stale_spec", "editor nodes are prohibited in stale_spec")
    }

    /**
     * SPEC 13.4/18.5: a notification surface spec is `{body: Node, meta?}`,
     * never a multi-view object. The body is a node tree; meta is the
     * optional §18.5 metadata (channel, ongoing, category, priority,
     * chronometer, actions). Notification surfaces have no input drafts,
     * so nothing is returned.
     */
    fun validateNotificationSpec(spec: JsonElement?, path: String = "spec",
                                 maxCaptureFields: Long = 64,
                                 advertisedTypes: Set<String>? = null,
                                 advertisedBuiltins: Set<String>? = null,
                                 advertisedFeatures: Set<String>? = null,
                                 maxChartPoints: Long = Long.MAX_VALUE,
                                 maxCanvasOps: Long = Long.MAX_VALUE,
                                 maxRichSpans: Long = Long.MAX_VALUE,
                                 maxTableCells: Long = Long.MAX_VALUE,
                                 nodeVocabulary: NodeVocabulary = EBP_NODE_VOCABULARY,
                                 offlineWakeGranted: Boolean = false) {
        if (spec !is JsonObject) throw ContentInvalid(path, "must be an object")
        if ("views" in spec) throw ContentInvalid(path, "multi-view prohibited")
        for (k in spec.keys) if (k != "body" && k != "meta")
            throw ContentInvalid("$path.$k", "unknown notification member")
        val body = spec["body"]
        if (body !is JsonObject || body.stringOrNull("t") == null)
            throw ContentInvalid("$path.body", "must be a node")
        // SPEC 17.1: gate the body to the notification profile's node_types.
        validateSurfaceSpec(body, "$path.body", maxCaptureFields,
            maxChartPoints = maxChartPoints, maxCanvasOps = maxCanvasOps,
            maxRichSpans = maxRichSpans, maxTableCells = maxTableCells,
            advertisedTypes = advertisedTypes, advertisedBuiltins = advertisedBuiltins,
            advertisedFeatures = advertisedFeatures,
            nodeVocabulary = nodeVocabulary,
            offlineWakeGranted = offlineWakeGranted)
        if ("meta" in spec) {
            val meta = spec.objOrNull("meta")
                ?: throw ContentInvalid("$path.meta", "must be an object")
            validateNotificationMeta(meta, "$path.meta", offlineWakeGranted)
        }
    }

    /**
     * Amendment #183 widget wrapper. Every adaptive body is one atomic
     * document, so IDs, node count, depth, actions, and aggregate limits are
     * shared even though only one body is presented at a time.
     */
    fun validateWidgetSpec(
        spec: JsonElement?,
        path: String = "spec",
        maxCaptureFields: Long = 64,
        advertisedTypes: Set<String>? = null,
        advertisedBuiltins: Set<String>? = null,
        advertisedFeatures: Set<String>? = null,
        nodeVocabulary: NodeVocabulary = EBP_NODE_VOCABULARY,
        advertisedMembers: ProfileMemberSupport? = null,
        maxNodes: Int = MAX_WIDGET_NODES,
        maxLazyItems: Int = MAX_WIDGET_LAZY_ITEMS,
        maxNodeDepth: Int = MAX_WIDGET_NODE_DEPTH,
        maxSizeVariants: Int = MAX_WIDGET_SIZE_VARIANTS,
        offlineWakeGranted: Boolean = false,
    ) {
        val wrapper = spec as? JsonObject
            ?: throw ContentInvalid(path, "widget spec must be an object")
        val allowed = WIDGET_SURFACE_REQUIRED + WIDGET_SURFACE_OPTIONAL
        for (member in WIDGET_SURFACE_REQUIRED) {
            if (member !in wrapper)
                throw ContentInvalid(path, "widget spec missing $member")
        }
        for (member in wrapper.keys) {
            if (member !in allowed)
                throw ContentInvalid("$path.$member", "unknown widget member")
            if (advertisedMembers != null && member !in advertisedMembers.surface)
                throw ContentInvalid(
                    "$path.$member",
                    "surface member is not advertised by the widget profile",
                )
        }
        if (wrapper.stringOrNull("title") == null)
            throw ContentInvalid("$path.title", "must be a string")

        val ctx = Ctx(
            maxCaptureFields = maxCaptureFields,
            maxChartPoints = Long.MAX_VALUE,
            maxCanvasOps = Long.MAX_VALUE,
            maxRichSpans = Long.MAX_VALUE,
            maxTableCells = Long.MAX_VALUE,
            advertisedTypes = advertisedTypes,
            advertisedBuiltins = advertisedBuiltins,
            advertisedFeatures = advertisedFeatures,
            advertisedMembers = advertisedMembers,
            nodeVocabulary = nodeVocabulary,
            maxNodes = maxNodes,
            maxNodeDepth = maxNodeDepth,
            maxLazyItems = maxLazyItems,
            offlineWakeGranted = offlineWakeGranted,
        )
        fun walkRoot(value: JsonElement?, rootPath: String) {
            val node = value as? JsonObject
                ?: throw ContentInvalid(rootPath, "must be a Node")
            if (node.stringOrNull("t") == null)
                throw ContentInvalid(rootPath, "node missing discriminator t")
            walkNode(node, rootPath, ctx)
        }
        walkRoot(wrapper["body"], "$path.body")
        wrapper["empty"]?.let { walkRoot(it, "$path.empty") }
        wrapper["header_action"]?.let { action ->
            validateAction(
                action as? JsonObject
                    ?: throw ContentInvalid(
                        "$path.header_action",
                        "must be an ActionDescriptor",
                    ),
                "$path.header_action",
                "header_action",
                ctx,
            )
        }
        wrapper["size_variants"]?.let { value ->
            val variants = value as? JsonArray
                ?: throw ContentInvalid("$path.size_variants", "must be an array")
            if (variants.size > maxSizeVariants)
                throw ContentInvalid(
                    "$path.size_variants",
                    "exceeds target max_size_variants",
                )
            val variantAllowed =
                WIDGET_SIZE_VARIANT_REQUIRED + WIDGET_SIZE_VARIANT_OPTIONAL
            variants.forEachIndexed { index, element ->
                val variantPath = "$path.size_variants[$index]"
                val variant = element as? JsonObject
                    ?: throw ContentInvalid(variantPath, "must be an object")
                for (member in WIDGET_SIZE_VARIANT_REQUIRED) {
                    if (member !in variant)
                        throw ContentInvalid(variantPath, "missing $member")
                }
                for (member in variant.keys) {
                    if (member !in variantAllowed)
                        throw ContentInvalid(
                            "$variantPath.$member",
                            "unknown WidgetSizeVariant member",
                        )
                }
                for (dimension in listOf("min_width", "min_height")) {
                    val number = variant[dimension]?.asDoubleOrNull()
                    if (number == null || !number.isFinite() || number < 0.0)
                        throw ContentInvalid(
                            "$variantPath.$dimension",
                            "must be a non-negative dp number",
                        )
                }
                walkRoot(variant["body"], "$variantPath.body")
            }
        }
        val statefuls = finishDocument(ctx, wrapper, path)
        if (statefuls.isNotEmpty())
            throw ContentInvalid(path, "stateful nodes are prohibited in widget surfaces")
    }

    private val PRIORITIES = setOf("min", "low", "default", "high", "max")

    private fun validateNotificationMeta(
        meta: JsonObject,
        path: String,
        offlineWakeGranted: Boolean,
    ) {
        val allowed = setOf("channel", "ongoing", "category", "priority",
            "chronometer", "actions")
        for (k in meta.keys) if (k !in allowed)
            throw ContentInvalid("$path.$k", "unknown meta member")
        // A non-null map read IS the presence test now, so the old
        // `opt(k)?.takeIf { has(k) }` pairing collapses into one lookup. An
        // explicit JSON null still REJECTS — org.json's opt handed back its
        // NULL sentinel, which failed the `is String` test, and JsonNull
        // fails the string reader the same way.
        meta["channel"]?.let {
            val s = it.asStringOrNull()
            if (s == null || !IDENTIFIER.matches(s))
                throw ContentInvalid("$path.channel", "must be an identifier")
        }
        meta["category"]?.let {
            val s = it.asStringOrNull()
            if (s == null || !IDENTIFIER.matches(s))
                throw ContentInvalid("$path.category", "must be an identifier")
        }
        if ("ongoing" in meta && meta.boolOrNull("ongoing") == null)
            throw ContentInvalid("$path.ongoing", "must be a boolean")
        if ("priority" in meta && !meta["priority"].isOneOf(PRIORITIES))
            throw ContentInvalid("$path.priority", "min|low|default|high|max")
        meta.objOrNull("chronometer")?.let { chrono ->
            // SPEC 4.3/18.5: base_ms is a non-negative epoch-millis INTEGER,
            // not any Number (a fractional or negative timestamp is invalid).
            val base = chrono["base_ms"]?.asDoubleOrNull()
            if (base == null || base != Math.floor(base) || base < 0)
                throw ContentInvalid("$path.chronometer.base_ms",
                    "must be a non-negative epoch-millis integer")
            if ("count_down" in chrono && chrono.boolOrNull("count_down") == null)
                throw ContentInvalid("$path.chronometer.count_down", "must be a boolean")
        }
        meta.arrOrNull("actions")?.let { actions ->
            for (i in actions.indices) {
                val a = actions[i] as? JsonObject
                    ?: throw ContentInvalid("$path.actions[$i]", "must be an object")
                validateNotificationAction(
                    a,
                    "$path.actions[$i]",
                    offlineWakeGranted,
                )
            }
        }
    }

    private fun validateNotificationAction(
        a: JsonObject,
        path: String,
        offlineWakeGranted: Boolean,
        injectedMembers: Set<String> = emptySet(),
        allowOpenSurface: Boolean = false,
    ) {
        val allowed = setOf("label", "on_tap", "icon", "dismiss", "input")
        for (k in a.keys) if (k !in allowed)
            throw ContentInvalid("$path.$k", "unknown action member")
        val label = a.stringOrNull("label")
        if (label == null || label.isEmpty())
            throw ContentInvalid("$path.label", "non-empty string required")
        val onTap = a.objOrNull("on_tap")
            ?: throw ContentInvalid("$path.on_tap", "required")
        // SPEC 14.2/18.5: a notification action's on_tap MUST be a remote
        // ActionDescriptor — the notification profile advertises no builtins and
        // there is no context-less builtin execution path, so a builtin on_tap
        // would validate but throw at tap time.
        if ("builtin" in onTap)
            throw ContentInvalid("$path.on_tap", "notification action must be a remote action, not a builtin")
        if ("capture_fields" in onTap)
            throw ContentInvalid("$path.on_tap", "must not capture_fields")
        onTap.objOrNull("args")?.let { args ->
            for (member in injectedMembers) if (member in args)
                throw ContentInvalid(
                    "$path.on_tap.args.$member",
                    "conflicts with injected value",
                )
        }
        // LD-19: identifiers carry the SPEC 4.4/4.5 128-octet bound, not
        // just the grammar — this is the node-id check applied to the two
        // sites that missed it (icon here, input.key below).
        if ("icon" in a) {
            val icon = a.stringOrNull("icon")
            if (icon == null || !IDENTIFIER.matches(icon) ||
                icon.toByteArray(Charsets.UTF_8).size > WireLimits.MAX_IDENTIFIER_OCTETS)
                throw ContentInvalid("$path.icon", "must be an identifier")
        }
        val dismiss = a.boolOrNull("dismiss")
        if ("dismiss" in a && dismiss == null)
            throw ContentInvalid("$path.dismiss", "must be a boolean")
        val hasInput = "input" in a
        if (hasInput) {
            val input = a.objOrNull("input")
                ?: throw ContentInvalid("$path.input", "must be an object")
            for (k in input.keys) if (k != "hint" && k != "key")
                throw ContentInvalid("$path.input.$k", "unknown input member")
            if ("hint" in input && input.stringOrNull("hint") == null)
                throw ContentInvalid("$path.input.hint", "must be a string")
            if ("key" in input) {
                val key = input.stringOrNull("key")
                if (key == null || !IDENTIFIER.matches(key) ||
                    key.toByteArray(Charsets.UTF_8).size > WireLimits.MAX_IDENTIFIER_OCTETS)
                    throw ContentInvalid("$path.input.key", "must be an identifier")
            }
        }
        // SPEC 18.5: when input or dismiss:true is present, on_tap MUST be
        // a remote ActionDescriptor; an inline reply MUST NOT capture_fields.
        val requiresRemote = hasInput || dismiss == true
        val isRemote = "action" in onTap && "builtin" !in onTap
        if (requiresRemote && !isRemote)
            throw ContentInvalid("$path.on_tap", "must be a remote action for input/dismiss")
        if ("open_surface" in onTap && !allowOpenSurface)
            throw ContentInvalid("$path.on_tap.open_surface",
                "action.open_surface is not valid in a notification context")
        if ("open_surface" in onTap && allowOpenSurface) {
            val target = onTap.stringOrNull("open_surface")
            if (target == null || !target.startsWith("app:") ||
                !APP_SURFACE_ID.matches(target))
                throw ContentInvalid(
                    "$path.on_tap.open_surface",
                    "must be an app Surface ID",
                )
        }
        // SPEC 14.1/14.2: validate the descriptor itself with the SAME rules
        // the surface path uses — exactly-one action/builtin, a dotted action
        // name, a known offline policy, ttl_s only for queue/wake and in
        // 1..604800, no ttl_s/dedupe on drop, and a globally-known builtin.
        if (("action" in onTap) == ("builtin" in onTap))
            throw ContentInvalid("$path.on_tap", "exactly one of action/builtin")
        if ("action" in onTap) {
            val name = onTap.stringOrNull("action")
                ?: throw ContentInvalid("$path.on_tap.action", "must be a string")
            if ('.' !in name)
                throw ContentInvalid("$path.on_tap.action", "action names contain a dot")
            // org.json's `optString(k, d)` folded ABSENT and explicit JSON null
            // into the default but STRINGIFIED anything else BEFORE the
            // whitelist test, so `when_offline: 5` read as "5" and rejected.
            // `stringOr` would fold that 5 into the default and let it pass —
            // looser, not stricter — so the read is spelled out here: the fold
            // for null/absent, a refusal for a present non-string.
            val policy = if (onTap.isNullOrAbsent("when_offline")) OFFLINE_DEFAULT
                         else onTap.stringOrNull("when_offline")
            if (policy == null || policy !in OFFLINE_POLICIES)
                throw ContentInvalid("$path.on_tap.when_offline", "unknown offline policy")
            if (policy == "wake" && !offlineWakeGranted)
                throw ContentInvalid(
                    "$path.on_tap.when_offline",
                    "wake requires the offline.wake grant",
                )
            if (policy in setOf("queue", "wake") && "ttl_s" !in onTap)
                throw ContentInvalid("$path.on_tap", "$policy requires ttl_s")
            if (policy == "drop" && ("ttl_s" in onTap || "dedupe" in onTap))
                throw ContentInvalid("$path.on_tap", "ttl_s/dedupe are invalid for drop")
            if ("ttl_s" in onTap) {
                // Read as binary64, not as an integer: `ttl_s: 60.0` from an
                // older peer is accepted traffic (PreSwapNumberTest pins it),
                // and the integrality rule is the floor test below.
                val d = onTap["ttl_s"]?.asDoubleOrNull()
                    ?: throw ContentInvalid("$path.on_tap.ttl_s", "must be an integer 1..604800")
                if (d != Math.floor(d) || d.isInfinite() || d < 1.0 || d > 604800.0)
                    throw ContentInvalid("$path.on_tap.ttl_s", "must be an integer 1..604800")
            }
        } else {
            val name = onTap.stringOrNull("builtin")
                ?: throw ContentInvalid("$path.on_tap.builtin", "must be a string")
            if (name !in ACTION_SCHEMA)
                throw ContentInvalid("$path.on_tap.builtin", "unknown builtin $name")
        }
    }

    /** Validate a Section 18.6 reminder action. Reminder occurrences inject
     * their durable identity and may carry the negotiated app-surface launch
     * adjunct, but otherwise use the exact Section 18.5 action shape. */
    fun validateReminderAction(
        action: JsonObject,
        path: String,
        offlineWakeGranted: Boolean,
    ) = validateNotificationAction(
        action,
        path,
        offlineWakeGranted,
        injectedMembers = setOf("owner", "reminder_id"),
        allowOpenSurface = true,
    )

    private fun containsEditor(value: JsonElement?): Boolean = when (value) {
        is JsonObject -> value["t"]?.asStringOrNull() == "editor" ||
            value.any { (key, child) ->
                key !in OPAQUE_NODE_WALK_MEMBERS && containsEditor(child)
            }
        is JsonArray -> value.any { containsEditor(it) }
        else -> false
    }

    // ------------------------------------------------------------ walking

    /**
     * Generic descent for a value that is not itself a schema-declared node
     * position: descends arbitrary structure to validate nested nodes and
     * the action descriptors on container items (menu/tab/table entries).
     * The strict node-position rules live in [walkNode].
     */
    private fun walkValue(
        value: JsonElement,
        path: String,
        ctx: Ctx,
        siblingKeys: MutableMap<String, String>,
        parentType: String?,
    ) {
        when (value) {
            is JsonArray ->
                for (i in value.indices)
                    walkValue(value[i], "$path[$i]", ctx, siblingKeys, parentType)
            is JsonObject ->
                if ("t" in value) {
                    // Intermediate schema objects do not create presentation
                    // parents. The first Nodes reached through them are all
                    // siblings of the nearest enclosing Node (SPEC 16.1).
                    walkNode(value, path, ctx, siblingKeys, parentType)
                } else {
                    for ((key, child) in value) {
                        if (key in OPAQUE_NODE_WALK_MEMBERS) Unit
                        else if (key in ACTION_HOOK_KEYS && child is JsonObject)
                            validateAction(child, "$path.$key", key, ctx)
                        else if ((key == "swipe_start" || key == "swipe_end") && child is JsonObject)
                            validateSwipeSide(child, "$path.$key", key, ctx)
                        else walkValue(
                            child,
                            "$path.$key",
                            ctx,
                            siblingKeys,
                            parentType,
                        )
                    }
                }
            else -> Unit // scalars carry no schema
        }
    }

    private fun walkNode(
        node: JsonObject,
        path: String,
        ctx: Ctx,
        siblingKeys: MutableMap<String, String>? = null,
        parentType: String? = null,
    ) {
        // SPEC 4.5: at most 10,000 nodes in one surface snapshot; count
        // before descending so an over-limit tree rejects, not renders.
        if (++ctx.nodeCount > ctx.maxNodes)
            throw ContentInvalid(path, "exceeds max_nodes_per_snapshot or target max_nodes")
        // SPEC 4.5/16.1 (amendment #108): and at most 20 levels deep — the
        // receiver's JSON-container limit is not a budget a sender can spend,
        // because host encoders cap well below it.
        if (++ctx.nodeDepth > ctx.maxNodeDepth) {
            ctx.nodeDepth--
            throw ContentInvalid(path, "node-depth")
        }
        try {
            val semanticCollection = validateSemantics(node, path, ctx)
            validateNode(node, path, ctx, parentType)
            node.stringOrNull("key")?.let { key ->
                val first = siblingKeys?.putIfAbsent(key, path)
                if (first != null)
                    throw ContentInvalid("$path.key",
                        "duplicate sibling key (first at $first)")
            }
            // SPEC 16.2: unknown node types degrade — their subtrees are scanned
            // for nested known nodes but not held to per-type structural rules.
            val t = node.stringOr("t")
            // SPEC 17.1/16.2: a known type absent from the target profile
            // degrades exactly like an unknown type — its subtree is scanned,
            // but its per-type hooks/schema are not applied and it dispatches
            // nothing.
            val known = ctx.nodeVocabulary.schema.containsKey(t) &&
                (ctx.advertisedTypes == null || t in ctx.advertisedTypes)
            val childSiblingKeys = mutableMapOf<String, String>()
            if (semanticCollection != null)
                ctx.semanticCollections.add(semanticCollection)
            try {
                for ((key, child) in node) {
                    when {
                        key in OPAQUE_NODE_WALK_MEMBERS -> Unit
                        // Explicitly checked above; future semantics members
                        // remain receiver-opaque.
                        key == "semantics" -> Unit
                        // SPEC 13.8.5: the Materializer expanded the template
                        // into `children`, which is walked as the ordinary
                        // subtree it is; the authored template is not a node
                        // position. A snapshot that reached here unexpanded
                        // was rejected by SurfaceStore before validation.
                        key == "template" -> Unit
                        known && key in ACTION_HOOK_KEYS -> {
                            // SPEC 17.1: an `on_*` member is an
                            // ActionDescriptor.
                            if (child !is JsonObject)
                                throw ContentInvalid(
                                    "$path.$key",
                                    "action descriptor must be an object",
                                )
                            validateAction(child, "$path.$key", key, ctx,
                                ownerId = node.stringOrNull("id"))
                        }
                        known && (key == "swipe_start" || key == "swipe_end") -> {
                            if (child !is JsonObject)
                                throw ContentInvalid(
                                    "$path.$key",
                                    "swipe side must be an object",
                                )
                            validateSwipeSide(child, "$path.$key", key, ctx)
                        }
                        known && key == "children" -> {
                            // SPEC 17.1: `children` is an array of Nodes.
                            // SPEC 4.5: at most 10,000 children of one node.
                            val children = child as? JsonArray
                                ?: throw ContentInvalid(
                                    "$path.children",
                                    "children must be an array of nodes",
                                )
                            if (children.size > WireLimits.MAX_CHILDREN_PER_NODE)
                                throw ContentInvalid(
                                    "$path.children",
                                    "exceeds max_children_per_node",
                                )
                            if (t == "lazy_column" && children.size > ctx.maxLazyItems)
                                throw ContentInvalid(
                                    "$path.children",
                                    "exceeds target max_lazy_items",
                                )
                            for (index in children.indices) {
                                val element = children[index] as? JsonObject
                                    ?: throw ContentInvalid(
                                        "$path.children[$index]",
                                        "child must be a node object",
                                    )
                                if (element.stringOrNull("t") == null)
                                    throw ContentInvalid(
                                        "$path.children[$index]",
                                        "child node missing discriminator t",
                                    )
                                walkNode(
                                    element,
                                    "$path.children[$index]",
                                    ctx,
                                    childSiblingKeys,
                                    t,
                                )
                            }
                        }
                        // Variant.content roots live below distinct, opaque
                        // variant values. They are separate presentation
                        // branches, not siblings of one another; descendant
                        // keys may deliberately repeat across alternatives.
                        known && t == "variant_host" && key == "variants" -> {
                            val variants = child as JsonArray
                            for (index in variants.indices) {
                                val content = (variants[index] as JsonObject)
                                    .getValue("content") as JsonObject
                                walkNode(
                                    content,
                                    "$path.variants[$index].content",
                                    ctx,
                                    parentType = t,
                                )
                            }
                        }
                        else -> walkValue(
                            child,
                            "$path.$key",
                            ctx,
                            childSiblingKeys,
                            // An unsupported node degrades to its descendants;
                            // it cannot grant renderer-owned parent behavior.
                            // Passing its raw discriminator here would let an
                            // unadvertised lazy_column satisfy a sticky-child
                            // rule even though it cannot render as one.
                            if (known) t else null,
                        )
                    }
                }
            } finally {
                if (semanticCollection != null) {
                    ctx.semanticCollections.removeAt(
                        ctx.semanticCollections.lastIndex,
                    )
                }
            }
        } finally {
            ctx.nodeDepth--
        }
    }

    /**
     * Validate the universal Semantics envelope before type/profile degrade.
     * Unknown members are deliberately ignored for compatible growth, while
     * every recognized member and nested descriptor remains fully gated.
     */
    private fun validateSemantics(
        node: JsonObject,
        path: String,
        ctx: Ctx,
    ): SemanticCollectionBounds? {
        if ("semantics" !in node) return null
        ctx.advertisedMembers?.let { support ->
            if ("semantics" !in support.universal) {
                throw ContentInvalid(
                    "$path.semantics",
                    "member is not advertised by the target profile",
                )
            }
        }
        val semantics = node.objOrNull("semantics")
            ?: throw ContentInvalid("$path.semantics", "must be an object")
        val semanticPath = "$path.semantics"

        ctx.advertisedMembers?.let { support ->
            val known = SEMANTICS_SCHEMA.required + SEMANTICS_SCHEMA.optional
            semantics.keys.filter { it in known && it !in support.semantics }
                .firstOrNull()
                ?.let { member ->
                    throw ContentInvalid(
                        "$semanticPath.$member",
                        "member is not advertised by the target profile",
                    )
                }
        }

        for ((member, fieldType) in SEMANTICS_SCHEMA.fieldTypes) {
            if (member !in semantics) continue
            when (fieldType) {
                "non-empty-plain-string" -> {
                    val value = semantics.stringOrNull(member)
                    if (value == null || value.isEmpty())
                        throw ContentInvalid(
                            "$semanticPath.$member",
                            "must be a non-empty plain string",
                        )
                }
                "integer-1-6" -> {
                    val value = integralLongOrNull(semantics[member])
                    if (value == null || value !in 1L..6L)
                        throw ContentInvalid(
                            "$semanticPath.$member",
                            "must be an integer 1..6",
                        )
                }
                "live-region-enum" -> {
                    if (semantics.stringOrNull(member) !in SEMANTIC_LIVE_REGIONS)
                        throw ContentInvalid(
                            "$semanticPath.$member",
                            "must be polite or assertive",
                        )
                }
                "boolean" -> {
                    if (semantics.boolOrNull(member) == null)
                        throw ContentInvalid(
                            "$semanticPath.$member",
                            "must be a boolean",
                        )
                }
                "finite-number" -> {
                    val value = semantics[member]?.asDoubleOrNull()
                    if (value == null || !value.isFinite())
                        throw ContentInvalid(
                            "$semanticPath.$member",
                            "must be a finite number",
                        )
                }
                "semantic-collection-object",
                "semantic-collection-item-object",
                "semantic-action-array" -> Unit // Dedicated checks below.
                else -> error(
                    "unsupported generated Semantics field type $fieldType",
                )
            }
        }

        val collection = if ("collection" in semantics) {
            validateSemanticCollection(
                semantics["collection"],
                "$semanticPath.collection",
            )
        } else {
            null
        }
        if ("collection_item" in semantics) {
            val item = semantics["collection_item"] as? JsonObject
                ?: throw ContentInvalid(
                    "$semanticPath.collection_item",
                    "must be an object",
                )
            val itemPath = "$semanticPath.collection_item"
            val itemValues = validateSemanticIntegerObject(
                item,
                "collection_item",
                itemPath,
            )
            val rowIndex = itemValues.getValue("row_index")
            val rowSpan = itemValues.getValue("row_span")
            val columnIndex = itemValues.getValue("column_index")
            val columnSpan = itemValues.getValue("column_span")
            val ancestor = ctx.semanticCollections.lastOrNull()
                ?: throw ContentInvalid(
                    itemPath,
                    "requires an authored collection ancestor",
                )
            if (rowIndex + rowSpan > ancestor.rows) {
                throw ContentInvalid(itemPath, "row range exceeds ancestor collection")
            }
            if (columnIndex + columnSpan > ancestor.columns) {
                throw ContentInvalid(itemPath, "column range exceeds ancestor collection")
            }
        }

        if ("actions" in semantics) {
            val actions = semantics.arrOrNull("actions")
                ?: throw ContentInvalid(
                    "$semanticPath.actions",
                    "must be an array",
                )
            if (actions.size > MAX_SEMANTIC_ACTIONS_PER_NODE) {
                throw ContentInvalid(
                    "$semanticPath.actions",
                    "exceeds max_semantic_actions_per_node",
                )
            }
            val labels = mutableSetOf<String>()
            val actionSchema = SEMANTIC_OBJECT_SCHEMA.getValue("action")
            for (index in actions.indices) {
                val actionPath = "$semanticPath.actions[$index]"
                val action = actions[index] as? JsonObject
                    ?: throw ContentInvalid(actionPath, "must be an object")
                requireSemanticMembers(action, actionSchema, actionPath)
                val label = action.stringOrNull("label")
                if (label == null || label.isEmpty()) {
                    throw ContentInvalid(
                        "$actionPath.label",
                        "must be a non-empty plain string",
                    )
                }
                if (!labels.add(label)) {
                    throw ContentInvalid("$actionPath.label", "duplicate semantic action label")
                }
                val descriptor = action.objOrNull("on_action")
                    ?: throw ContentInvalid(
                        "$actionPath.on_action",
                        "must be an ActionDescriptor",
                    )
                validateAction(
                    descriptor,
                    "$actionPath.on_action",
                    "semantics.on_action",
                    ctx,
                    ownerId = node.stringOrNull("id"),
                )
            }
        }
        return collection
    }

    private fun validateSemanticCollection(
        value: JsonElement?,
        path: String,
    ): SemanticCollectionBounds {
        val collection = value as? JsonObject
            ?: throw ContentInvalid(path, "must be an object")
        val values = validateSemanticIntegerObject(
            collection,
            "collection",
            path,
        )
        return SemanticCollectionBounds(
            rows = values.getValue("row_count"),
            columns = values.getValue("column_count"),
        )
    }

    private fun validateSemanticIntegerObject(
        obj: JsonObject,
        schemaName: String,
        path: String,
    ): Map<String, Long> {
        val schema = SEMANTIC_OBJECT_SCHEMA.getValue(schemaName)
        requireSemanticMembers(obj, schema, path)
        return schema.fieldTypes.mapValues { (member, fieldType) ->
            val minimum = when (fieldType) {
                "non-negative-integer" -> 0L
                "positive-integer" -> 1L
                else -> error(
                    "unsupported generated $schemaName field type $fieldType",
                )
            }
            val value = integralLongOrNull(obj[member])
            if (value == null || value < minimum) {
                val description = if (minimum == 0L) {
                    "a non-negative integer"
                } else {
                    "a positive integer"
                }
                throw ContentInvalid("$path.$member", "must be $description")
            }
            value
        }
    }

    private fun requireSemanticMembers(
        obj: JsonObject,
        schema: SemanticObjectRow,
        path: String,
    ) {
        for (required in schema.required) {
            if (required !in obj)
                throw ContentInvalid("$path.$required", "is required")
        }
    }

    /** LD-10: enforce the contract FIELD_TYPES for the scalar categories.
     * Complex types (node/array/object/enum/varies-per-node) return without
     * a check — their dedicated validators run separately.
     *
     * The caller has already established that MEMBER is present, so the keyed
     * JsonAccess readers are exactly the old `opt(member) as? T` casts. */
    private fun checkScalarFieldType(t: String, member: String, node: JsonObject, path: String) {
        val p = "$path.$member"
        fun bad(want: String): Nothing = throw ContentInvalid(p, "$member must be $want")
        when (FIELD_TYPES[member]) {
            "boolean" -> if (node.boolOrNull(member) == null) bad("a boolean")
            "string", "yyyy-mm" -> if (node.stringOrNull(member) == null) bad("a string")
            "identifier" -> node.stringOrNull(member).let {
                if (it == null || !IDENTIFIER.matches(it) ||
                    it.toByteArray(Charsets.UTF_8).size > WireLimits.MAX_IDENTIFIER_OCTETS)
                    bad("an identifier")
            }
            "color" -> if (node.stringOrNull(member) == null) bad("a color string")
            "string-or-number" ->
                if (node.stringOrNull(member) == null &&
                    node[member]?.asDoubleOrNull() == null) bad("a string or number")
            "dp", "number" -> node[member]?.asDoubleOrNull().let {
                if (it == null || it.isInfinite() || it.isNaN()) bad("a finite number")
            }
            "non-negative-integer" ->
                if ((integralLongOrNull(node[member]) ?: -1) < 0) bad("a non-negative integer")
            "positive-integer" ->
                if ((integralLongOrNull(node[member]) ?: 0) < 1) bad("a positive integer")
            "integer-1-12" -> if (integralLongOrNull(node[member])
                    .let { it == null || it < 1 || it > 12 })
                bad("an integer 1..12")
            "integer-1-31" -> if (integralLongOrNull(node[member])
                    .let { it == null || it < 1 || it > 31 })
                bad("an integer 1..31")
            else -> Unit // enum, font-weight, varies-per-node, and complex types
        }
    }

    /** Enforce the generated §17.4 `text_input` constraint envelope.
     *
     * Compose indexes strings in UTF-16 code units, but the wire contract
     * deliberately does not: authored selection and length members count
     * Unicode scalar values. Keeping this conversion at admission prevents a
     * renderer from accepting an apparently in-range offset that bisects an
     * astral-plane character. */
    private fun validateTextInput(node: JsonObject, path: String, text: String?) {
        val authored = text ?: ""
        val scalarLength = textInputScalarLength(authored).toLong()

        if (node.boolOr("password")) {
            if (node.boolOr("clear_on_submit"))
                throw ContentInvalid(
                    "$path.clear_on_submit",
                    "password clear_on_submit must be absent or false",
                )
            node.objOrNull("on_submit")?.let { submit ->
                val capture = submit.arrOrNull("capture_fields")
                val id = node.stringOrNull("id")
                if (id == null || capture?.any { it.asStringOrNull() == id } != true)
                    throw ContentInvalid(
                        "$path.on_submit.capture_fields",
                        "password submit must capture its own id",
                    )
                if ("action" in submit) {
                    val policy = if ("when_offline" in submit)
                        submit.stringOrNull("when_offline") else OFFLINE_DEFAULT
                    if (policy != TEXT_INPUT_CONTRACT.password.remotePolicy)
                        throw ContentInvalid(
                            "$path.on_submit.when_offline",
                            "password submit must use drop",
                        )
                }
            }
        }

        if (node.boolOr("clear_on_submit")) {
            val submit = node.objOrNull("on_submit")
            if (submit == null || "action" !in submit)
                throw ContentInvalid(
                    "$path.clear_on_submit",
                    "requires ${TEXT_INPUT_CONTRACT.clearOnSubmit.requires}",
                )
        }

        if ("selection" in node) {
            val selection = node.arrOrNull("selection")
                ?: throw ContentInvalid(
                    "$path.selection",
                    "selection must be a two-integer array",
                )
            if (selection.size != 2)
                throw ContentInvalid(
                    "$path.selection",
                    "selection must be a two-integer array",
                )
            val start = integralLongOrNull(selection[0])
            val end = integralLongOrNull(selection[1])
            if (start == null || end == null ||
                start > EbpJson.MAX_SAFE_INTEGER || end > EbpJson.MAX_SAFE_INTEGER)
                throw ContentInvalid(
                    "$path.selection",
                    "selection must be a two-integer array",
                )
            if (start < TEXT_INPUT_CONTRACT.selection.minimum ||
                end < TEXT_INPUT_CONTRACT.selection.minimum)
                throw ContentInvalid(
                    "$path.selection",
                    "selection offsets must be non-negative",
                )
            if (start > end)
                throw ContentInvalid(
                    "$path.selection",
                    "selection start must not exceed end",
                )
            if (end > scalarLength)
                throw ContentInvalid(
                    "$path.selection",
                    "selection exceeds authored value",
                )
        }

        val maxLength = integralLongOrNull(node["max_length"])
        if (maxLength != null && maxLength > EbpJson.MAX_SAFE_INTEGER)
            throw ContentInvalid(
                "$path.max_length",
                "max_length must be a positive integer",
            )
        if (maxLength != null && scalarLength > maxLength)
            throw ContentInvalid("$path.value", "value exceeds max_length")

        if (!textInputFilterMatches(authored, node.stringOrNull("filter")))
            throw ContentInvalid("$path.value", "value violates filter")

        val submitRequirement = TEXT_INPUT_CONTRACT.hideKeyboardOnSubmitRequires
        if (node.boolOr("hide_keyboard_on_submit") && submitRequirement !in node)
            throw ContentInvalid(
                "$path.hide_keyboard_on_submit",
                "hide_keyboard_on_submit requires $submitRequirement",
            )

        node["content_padding"]?.asDoubleOrNull()?.let { padding ->
            if (padding < 0.0)
                throw ContentInvalid(
                    "$path.content_padding",
                    "content_padding must be non-negative",
                )
        }

        node.stringOrNull("mask")?.let { mask ->
            val slot = TEXT_INPUT_CONTRACT.mask.slot
            if (textInputScalarLength(mask) == 0 ||
                textInputMaskSlotCount(mask) < TEXT_INPUT_CONTRACT.mask.minimumSlots)
                throw ContentInvalid(
                    "$path.mask",
                    "mask must contain at least one $slot slot",
                )
            for (member in TEXT_INPUT_CONTRACT.mask.incompatibleWith) {
                val present = when (member) {
                    "password" -> node.boolOr(member)
                    "syntax" -> member in node
                    else -> error("unsupported generated mask incompatibility $member")
                }
                if (present)
                    throw ContentInvalid(
                        "$path.mask",
                        "mask is incompatible with $member",
                    )
            }
        }

        if ("suggestions" in node) {
            // Amendment #202: whole words to complete, never the caret.
            val rule = TEXT_INPUT_CONTRACT.suggestions
            val words = node["suggestions"] as? JsonArray
            if (words == null || words.size !in rule.minItems..rule.maxItems)
                throw ContentInvalid(
                    "$path.suggestions",
                    "suggestions must be ${rule.minItems} to ${rule.maxItems} strings",
                )
            words.forEachIndexed { index, word ->
                val text = (word as? JsonPrimitive)?.takeIf { it.isString }?.content
                if (text == null ||
                    textInputScalarLength(text) !in rule.itemMinLength..rule.itemMaxLength ||
                    text.any(Char::isWhitespace))
                    throw ContentInvalid(
                        "$path.suggestions[$index]",
                        "must be ${rule.itemMinLength} to ${rule.itemMaxLength} scalars without whitespace",
                    )
            }
            for (member in rule.incompatibleWith) {
                val present = when (member) {
                    "password" -> node.boolOr(member)
                    "mask" -> member in node
                    else -> error("unsupported generated suggestions incompatibility $member")
                }
                if (present)
                    throw ContentInvalid(
                        "$path.suggestions",
                        "suggestions are incompatible with $member",
                    )
            }
        }
    }

    private fun validateNode(
        node: JsonObject,
        path: String,
        ctx: Ctx,
        parentType: String?,
    ) {
        val t = node.stringOrNull("t")
            ?: throw ContentInvalid(path, "node discriminator t must be a string")
        // SPEC 16.1/16.3: universal identity attributes keep their declared
        // identifier type even on an unsupported node. A present wrong-typed
        // value is malformed, never equivalent to omission.
        fun identityMember(name: String): String? {
            if (name !in node) return null
            val value = node.stringOrNull(name)
                ?: throw ContentInvalid("$path.$name", "must be an identifier")
            if (!IDENTIFIER.matches(value) ||
                value.toByteArray(Charsets.UTF_8).size > WireLimits.MAX_IDENTIFIER_OCTETS)
                throw ContentInvalid("$path.$name", "invalid identifier")
            return value
        }
        identityMember("key")
        // Every authored node ID is unique across the complete document.
        identityMember("id")?.let { id ->
            if (!ctx.ids.add(id))
                throw ContentInvalid("$path.id", "duplicate node ID")
        }
        // SPEC 13.8.3: the Bind object's shape on every node that carries
        // one; resolution happened in the engine before this walk.
        if ("bind" in node) Materializer.checkBindShape(node, path)
        // SPEC 17.1: a type absent from the target profile is unsupported —
        // degrade like an unknown type (skip required members, per-type schema,
        // and stateful registration; the renderer renders its children only).
        if (ctx.advertisedTypes != null && t !in ctx.advertisedTypes) return
        val row = ctx.nodeVocabulary.schema[t]
            ?: return // SPEC 16.2: unknown types degrade
        ctx.nodeVocabulary.extensionOwner(t)?.let(ctx.activeExtensions::add)
        // SPEC 17.3: new edge hooks never inherit legacy whole-schema support.
        if (t == "lazy_column" && ctx.advertisedTypes != null && ctx.advertisedMembers == null) {
            for (hook in listOf("on_start_reached", "on_end_reached")) {
                if (hook in node) throw ContentInvalid("$path.$hook", "list edge hook requires explicit advertisement")
            }
        }
        ctx.advertisedMembers?.let { support ->
            val nodeMembers = support.nodes[t]
                ?: throw ContentInvalid(path, "target member map omits node type $t")
            for (member in node.keys) {
                if (member == "t") continue
                when {
                    member in UNIVERSAL_NODE_ATTRIBUTES &&
                        member !in support.universal ->
                        throw ContentInvalid(
                            "$path.$member",
                            "universal member is not advertised by the target profile",
                        )
                    member in row.required || member in row.optional ->
                        if (member !in nodeMembers) {
                            throw ContentInvalid(
                                "$path.$member",
                                "node member is not advertised by the target profile",
                            )
                        }
                }
            }
        }
        for (req in row.required)
            if (req !in node)
                throw ContentInvalid(path, "$t missing required $req")
        // LD-10: type-check each type-specific member against the contract's
        // FIELD_TYPES, for the coercion-prone SCALAR categories. A DEFAULTING
        // reader still cannot make this distinction after the swap:
        // `boolOr("enabled", true)` returns the DEFAULT for `enabled: 0`,
        // rendering a disabled node enabled, and `stringOr("title", "")`
        // turns `title: {...}` into an empty heading. (Half of the old hazard
        // did die with org.json — a defaulting read no longer stringifies the
        // object INTO the heading, and `boolOr("password", …)` no longer
        // accepts the string "true" — but the read is silent either way,
        // which is what this check exists to stop.) Scoped to members this
        // node's schema lists (so richer-grammar universal attrs are
        // untouched) and to scalar types (enum has §16.3 fallback semantics,
        // and node/array/object/varies-per-node members have dedicated
        // validators below).
        //
        // C3 scope caveat, recorded rather than papered over: because this
        // check is schema-scoped, it does NOT back-stop `password` read off a
        // non-text_input stateful in validateResetIds. The dropped string
        // coercion there is a LOOSENING, not a tightening: `password: "true"`
        // on a slider used to block a reset and no longer does. That input is
        // a spec-invalid extra member §16.3 tells a receiver to ignore, so the
        // practical blast radius is nil — but a future reader should not
        // assume every defaulting read was already type-checked here.
        for (member in row.required + row.optional)
            if (member in node) checkScalarFieldType(t, member, node, path)
        ctx.nodeVocabulary.extensionSchemas[t]?.let { schema ->
            validateExtensionNodeSchema(node, path, schema, ctx)
        }
        ctx.nodeVocabulary.trueRequiresParent[t]?.let { rule ->
            validateTrueRequiresParent(node, path, parentType, rule)
        }
        when (t) {
            "text_input" -> {
                val value = node["value"]
                if (value != null && value.asStringOrNull() == null)
                    throw ContentInvalid("$path.value", "text_input value must be a string")
                val text = value?.asStringOrNull()
                validateSingleLineValue(node, path)
                // SPEC 17.4: a snapshot must neither seed nor publish a
                // password. Keep the two diagnostics distinct so all
                // language validators witness the same failed rule.
                if (node.boolOr("password") && text != null && text.isNotEmpty())
                    throw ContentInvalid("$path.value",
                        "password value must be absent or empty")
                if (node.boolOr("password") && "on_change" in node)
                    throw ContentInvalid("$path.on_change",
                        "password on_change must be absent")
                validateLineCounts(node, path)
                validateTextInput(node, path, text)
            }
            "slider" -> {
                val values = node.arrOrNull("values")
                if (values != null) {
                    if ("min" in node || "max" in node)
                        throw ContentInvalid(path, "discrete slider must omit min and max")
                    if (values.size < 2)
                        throw ContentInvalid("$path.values", "at least two discrete values")
                    var prev = Double.NEGATIVE_INFINITY
                    for (i in values.indices) {
                        val n = values[i].asDoubleOrNull()
                            ?: throw ContentInvalid("$path.values[$i]", "must be a number")
                        if (n <= prev)
                            throw ContentInvalid("$path.values", "must be strictly increasing")
                        prev = n
                    }
                    // SPEC 17.4: a discrete value must equal one listed number
                    // (Section 4.3 numeric equality); default is the first.
                    if ("value" in node) {
                        val v = node.getValue("value")
                        if (v.asDoubleOrNull() == null)
                            throw ContentInvalid("$path.value", "must be a number")
                        // The element itself goes to jsonValueEquals now — the
                        // §4.3 comparison is over JSON values, and it compares
                        // numbers BY VALUE, so `2` still matches a listed `2.0`.
                        val listed = values.any { jsonValueEquals(it, v) }
                        if (!listed)
                            throw ContentInvalid("$path.value", "must equal a listed discrete value")
                    }
                    if ("value_end" in node) {
                        val v = node.getValue("value_end")
                        if (v.asDoubleOrNull() == null)
                            throw ContentInvalid("$path.value_end", "must be a number")
                        if (values.none { jsonValueEquals(it, v) })
                            throw ContentInvalid("$path.value_end", "must equal a listed discrete value")
                    }
                } else {
                    val min = node["min"]?.asDoubleOrNull() ?: 0.0
                    val max = node["max"]?.asDoubleOrNull() ?: 1.0
                    if (min >= max)
                        throw ContentInvalid(path, "slider min must be less than max")
                    // SPEC 17.4: a continuous value lies in the closed range.
                    if ("value" in node) {
                        val v = node["value"]?.asDoubleOrNull()
                            ?: throw ContentInvalid("$path.value", "must be a number")
                        if (v.isNaN() || v < min || v > max)
                            throw ContentInvalid("$path.value", "must be within min..max")
                    }
                    if ("value_end" in node) {
                        val v = node["value_end"]?.asDoubleOrNull()
                            ?: throw ContentInvalid("$path.value_end", "must be a number")
                        if (v.isNaN() || v < min || v > max)
                            throw ContentInvalid("$path.value_end", "must be within min..max")
                    }
                }
                // SPEC 17.4: both thumbs of a range keep their order.
                val start = node["value"]?.asDoubleOrNull()
                val end = node["value_end"]?.asDoubleOrNull()
                if (start != null && end != null && start > end)
                    throw ContentInvalid(path, "slider value must not exceed value_end")
            }
            "checkbox" -> {
                // SPEC 17.4/13.6: `state` and `checked` carry DIFFERENT value
                // schemas for the same id, so a node carrying both is content-
                // invalid rather than one silently outranking the other.
                if ("state" in node && "checked" in node)
                    throw ContentInvalid(path, "checkbox state and checked are mutually exclusive")
            }
            // §17.4: dropdown and segmented_button share enum_list's option
            // and value rules; dropdown's `editable` relaxes value-in-options
            // exactly as allow_add does (the typed text IS the value).
            "enum_list", "dropdown", "segmented_button" -> {
                // SPEC 16.1: a wrong-typed required member rejects (1201),
                // it never crashes the session — so arrOrNull, not reqArr.
                val options = node.arrOrNull("options")
                    ?: throw ContentInvalid("$path.options", "options must be an array")
                val seen = mutableListOf<JsonElement>()
                for (i in options.indices) {
                    val opt = options[i] as? JsonObject
                        ?: throw ContentInvalid("$path.options[$i]", "must be an object")
                    if ("label" !in opt || "value" !in opt)
                        throw ContentInvalid("$path.options[$i]", "needs label and value")
                    if (seen.any { jsonValueEquals(it, opt.getValue("value")) })
                        throw ContentInvalid("$path.options[$i]", "duplicate option value")
                    seen.add(opt.getValue("value"))
                }
                // SPEC 17.4: unless allow_add, every selected value appears in
                // options; multi_select values are an array of distinct values.
                if ("value" in node && !node.isNullOrAbsent("value")) {
                    val allowAdd = node.boolOr("allow_add") ||
                        (t == "dropdown" && node.boolOr("editable"))
                    fun checkMember(v: JsonElement, p: String) {
                        if (!allowAdd && seen.none { jsonValueEquals(it, v) })
                            throw ContentInvalid(p, "selected value not in options")
                    }
                    if (node.boolOr("multi_select")) {
                        val arr = node["value"] as? JsonArray
                            ?: throw ContentInvalid("$path.value", "multi-select value must be an array")
                        val chosen = mutableListOf<JsonElement>()
                        for (i in arr.indices) {
                            val v = arr[i]
                            if (chosen.any { jsonValueEquals(it, v) })
                                throw ContentInvalid("$path.value[$i]", "duplicate selected value")
                            chosen.add(v)
                            checkMember(v, "$path.value[$i]")
                        }
                    } else {
                        if (node["value"] is JsonArray)
                            throw ContentInvalid("$path.value", "single-select value must be scalar")
                        checkMember(node.getValue("value"), "$path.value")
                    }
                }
            }
            "text" -> validatePositiveInt(node, "max_lines", path)
            "rich_text" -> validateSpans(node["spans"], "$path.spans", ctx)
            "empty_state" ->
                // SPEC 17.2: action_label and on_tap together or both absent.
                if (("action_label" in node) != ("on_tap" in node))
                    throw ContentInvalid(path,
                        "action_label and on_tap must appear together or both be absent")
            "progress" ->
                if ("value" in node) {
                    val v = node["value"]?.asDoubleOrNull()
                        ?: throw ContentInvalid("$path.value", "must be a number 0..1")
                    if (v.isNaN() || v < 0.0 || v > 1.0)
                        throw ContentInvalid("$path.value", "must be a number 0..1")
                }
            "date_stamp" -> {
                validateIntRange(node, "day", 1, 31, path)
                validateIntRange(node, "month_index", 1, 12, path)
                if ("year" in node) {
                    val y = node["year"]?.asDoubleOrNull()
                    if (y == null || y != Math.floor(y) || y < 0)
                        throw ContentInvalid("$path.year", "must be a non-negative integer")
                }
            }
            "variant_host" -> validateVariantHost(node, path, ctx)
            "menu" -> {
                // SPEC 17.4: a menu carries exactly one of items|groups. A
                // MenuItem needs a label and an on_tap wherever it sits, and
                // has ONE trailing slot; a group is {label?, items} with a
                // non-empty item array.
                val hasItems = "items" in node
                val hasGroups = "groups" in node
                if (hasItems == hasGroups)
                    throw ContentInvalid(path, "menu carries exactly one of items|groups")
                fun checkItems(arr: kotlinx.serialization.json.JsonArray, at: String, nested: Boolean = false) {
                    for (i in arr.indices) {
                        val item = arr[i] as? JsonObject
                            ?: throw ContentInvalid("$at[$i]", "must be a MenuItem object")
                        if (item.stringOrNull("label") == null)
                            throw ContentInvalid("$at[$i].label", "MenuItem label must be a string")
                        if ("items" in item) {
                            // Amendment #203: a submenu row opens its items,
                            // one level deep, and has no action or trailing
                            // member of its own.
                            if (nested)
                                throw ContentInvalid("$at[$i].items", "submenus nest one level")
                            val sub = item.arrOrNull("items")
                            if (sub == null || sub.isEmpty())
                                throw ContentInvalid("$at[$i].items", "a submenu needs a non-empty MenuItem array")
                            for (member in SUBMENU_ROW_FORBIDDEN)
                                if (member in item)
                                    throw ContentInvalid("$at[$i].$member", "a submenu row carries no $member")
                            checkItems(sub, "$at[$i].items", nested = true)
                            continue
                        }
                        // A row that cannot dispatch is a row that does
                        // nothing when tapped; SPEC 17.4 has required this
                        // since format 6, and only the label was checked.
                        if (item["on_tap"] !is JsonObject)
                            throw ContentInvalid("$at[$i].on_tap", "MenuItem needs an ActionDescriptor")
                        if ("trailing_icon" in item && "trailing_text" in item)
                            throw ContentInvalid(
                                "$at[$i]",
                                "trailing_icon and trailing_text are mutually exclusive",
                            )
                        // Amendment #204: the unchecked glyph needs a checkable item.
                        if ("unchecked_icon" in item && "checked" !in item)
                            throw ContentInvalid("$at[$i].unchecked_icon", "requires checked")
                    }
                }
                if (hasGroups) {
                    val groups = node.arrOrNull("groups")
                        ?: throw ContentInvalid("$path.groups", "must be an array")
                    for (g in groups.indices) {
                        val grp = groups[g] as? JsonObject
                            ?: throw ContentInvalid("$path.groups[$g]", "must be a group object")
                        val gi = grp.arrOrNull("items")
                            ?: throw ContentInvalid("$path.groups[$g].items", "group items must be an array")
                        if (gi.size == 0)
                            throw ContentInvalid("$path.groups[$g].items", "group items must be non-empty")
                        checkItems(gi, "$path.groups[$g].items")
                    }
                } else {
                    node.arrOrNull("items")?.let { checkItems(it, "$path.items") }
                }
            }
            "reorderable_list" -> {
                // SPEC 17.3: every item has a unique key or id — else invalid.
                val items = node.arrOrNull("items")
                    ?: throw ContentInvalid("$path.items", "items must be an array")
                val keys = mutableSetOf<String>()
                for (i in items.indices) {
                    val item = items[i] as? JsonObject
                        ?: throw ContentInvalid("$path.items[$i]", "must be a node")
                    val k = item.stringOrNull("key") ?: item.stringOrNull("id")
                        ?: throw ContentInvalid("$path.items[$i]", "item needs a key or id")
                    if (!keys.add(k))
                        throw ContentInvalid("$path.items[$i]", "duplicate item key")
                }
            }
            "image" -> {
                // SPEC 17.2: no URI form is implicit — the url MUST be https or
                // a well-formed base64 data:image of a supported (non-active)
                // media type. Anything else (http, file, javascript:, svg,
                // malformed data:) is content-invalid. The per-form
                // advertisement gate and the SSRF/limit stack are runtime.
                if (!ImageGuards.isValidImageUrl(node.stringOr("url")))
                    throw ContentInvalid("$path.url",
                        "image url must be https or a supported base64 data:image")
            }
            "tabs" -> validateTabs(node, path)
            "tab_selector" -> validateTabSelector(node, path)
            "table" -> validateTable(node, path, ctx)
            "chart" -> validateChart(node, path, ctx)
            "canvas" -> validateCanvas(node, path, ctx)
            "month_grid" -> validateMonthGrid(node, path)
            "editor" -> {
                validateSingleLineValue(node, path)
                validateLineCounts(node, path)
                val hasDocument = "document" in node
                // SPEC 17.4: complete:true requires document.
                if (node.boolOr("complete") && !hasDocument)
                    throw ContentInvalid(path, "complete requires document")
                if ("toolbar" in node)
                    validateToolbar(node["toolbar"], "$path.toolbar", hasDocument)
            }
        }
        ctx.nodeVocabulary.selectionOptions[t]?.let { rule ->
            validateSelectionOptions(node, path, rule)
        }
        ctx.nodeVocabulary.atLeastOneNonEmpty[t]?.let { members ->
            if (members.none { member -> node.stringOr(member).isNotEmpty() })
                throw ContentInvalid(path,
                    "$t needs at least one non-empty member from ${members.sorted()}")
        }
        if (ctx.nodeVocabulary.isStateful(t, node)) {
            // SPEC 13.6: "a local `editor` draft requires publish_state: true
            // and no `document` in both snapshots. A synchronized editor never
            // participates in draft reconciliation." Registering a
            // synchronized editor as stateful let publishState write a
            // DURABLE draft for it (persisted, and reportable in the next
            // welcome's input_state) — the offline draft §19 forbids.
            // A `button`/`icon_button` is stateful only when it carries
            // `checked`: the toggle holds device state keyed on its id, while
            // a plain button holds none and MUST NOT be forced to carry an id
            // — every button already on the wire has none.
            val id = node.stringOrNull("id")
                ?: throw ContentInvalid(path, "$t requires an id")
            ctx.statefuls[id] = node
        }
    }

    /** Validate every declared member in one advertised format-2 node. */
    private fun validateExtensionNodeSchema(
        node: JsonObject,
        path: String,
        schema: ExtensionNodeSchema,
        ctx: Ctx,
    ) {
        for ((member, valueSchema) in schema.required) {
            val value = node[member]
                ?: throw ContentInvalid("$path.$member", "is required")
            validateExtensionValue(
                value,
                "$path.$member",
                valueSchema,
                ctx,
                member,
                node.stringOrNull("id"),
            )
        }
        for ((member, valueSchema) in schema.optional) {
            node[member]?.let { value ->
                validateExtensionValue(
                    value,
                    "$path.$member",
                    valueSchema,
                    ctx,
                    member,
                    node.stringOrNull("id"),
                )
            }
        }
    }

    /** Recursively validate one finite renderer-owned value grammar. */
    private fun validateExtensionValue(
        value: JsonElement,
        path: String,
        schema: ExtensionValueSchema,
        ctx: Ctx,
        memberName: String? = null,
        ownerId: String? = null,
    ) {
        fun invalid(reason: String): Nothing = throw ContentInvalid(path, reason)
        when (schema) {
            ExtensionValueSchema.BooleanValue -> {
                val primitive = value as? kotlinx.serialization.json.JsonPrimitive
                if (primitive == null || primitive.isString ||
                    primitive.content.toBooleanStrictOrNull() == null) {
                    invalid("must be a boolean")
                }
            }
            is ExtensionValueSchema.IntegerValue -> {
                val number = integralLongOrNull(value)
                    ?: invalid("must be an integer")
                if (number !in schema.minimum..schema.maximum) {
                    invalid("must be within ${schema.minimum}..${schema.maximum}")
                }
            }
            is ExtensionValueSchema.NumberValue -> {
                val number = value.asDoubleOrNull()
                if (number == null || !number.isFinite()) {
                    invalid("must be a finite number")
                }
                if (number < schema.minimum || number > schema.maximum) {
                    invalid("must be within ${schema.minimum}..${schema.maximum}")
                }
            }
            is ExtensionValueSchema.StringValue -> {
                val string = value.asStringOrNull()
                    ?: invalid("must be a string")
                if (string.length !in schema.minimumLength..schema.maximumLength) {
                    invalid(
                        "string length must be within " +
                            "${schema.minimumLength}..${schema.maximumLength}",
                    )
                }
            }
            is ExtensionValueSchema.EnumValue -> {
                val string = value.asStringOrNull()
                    ?: invalid("must be a string enum value")
                if (string !in schema.values) {
                    invalid("must be one of ${schema.values.sorted()}")
                }
            }
            is ExtensionValueSchema.ObjectValue -> {
                val objectValue = value as? JsonObject
                    ?: invalid("must be an object")
                val allowed = schema.required.keys + schema.optional.keys
                objectValue.keys.filter { it !in allowed }.sorted().firstOrNull()
                    ?.let { unknown ->
                        throw ContentInvalid("$path.$unknown", "unknown object member")
                    }
                for ((member, childSchema) in schema.required) {
                    val child = objectValue[member]
                        ?: throw ContentInvalid("$path.$member", "is required")
                    validateExtensionValue(
                        child,
                        "$path.$member",
                        childSchema,
                        ctx,
                        member,
                        ownerId,
                    )
                }
                for ((member, childSchema) in schema.optional) {
                    objectValue[member]?.let { child ->
                        validateExtensionValue(
                            child,
                            "$path.$member",
                            childSchema,
                            ctx,
                            member,
                            ownerId,
                        )
                    }
                }
            }
            is ExtensionValueSchema.ArrayValue -> {
                val array = value as? JsonArray ?: invalid("must be an array")
                if (array.size !in schema.minimumItems..schema.maximumItems) {
                    invalid(
                        "array size must be within " +
                            "${schema.minimumItems}..${schema.maximumItems}",
                    )
                }
                array.forEachIndexed { index, child ->
                    validateExtensionValue(
                        child,
                        "$path[$index]",
                        schema.items,
                        ctx,
                        ownerId = ownerId,
                    )
                }
            }
            is ExtensionValueSchema.IdentifierMapValue -> {
                val map = value as? JsonObject
                    ?: invalid("must be an identifier map")
                if (map.size !in schema.minimumEntries..schema.maximumEntries) {
                    invalid(
                        "map size must be within " +
                            "${schema.minimumEntries}..${schema.maximumEntries}",
                    )
                }
                for ((identifier, child) in map) {
                    if (!IDENTIFIER.matches(identifier) ||
                        identifier.toByteArray(Charsets.UTF_8).size >
                            WireLimits.MAX_IDENTIFIER_OCTETS) {
                        throw ContentInvalid("$path.$identifier", "invalid identifier key")
                    }
                    validateExtensionValue(
                        child,
                        "$path.$identifier",
                        schema.values,
                        ctx,
                        ownerId = ownerId,
                    )
                }
            }
            ExtensionValueSchema.NodeValue -> {
                val child = value as? JsonObject ?: invalid("must be a node")
                if (child.stringOrNull("t") == null) {
                    invalid("node missing discriminator t")
                }
            }
            is ExtensionValueSchema.NodeArrayValue -> {
                val children = value as? JsonArray
                    ?: invalid("must be an array of nodes")
                if (children.size !in schema.minimumItems..schema.maximumItems) {
                    invalid(
                        "node array size must be within " +
                            "${schema.minimumItems}..${schema.maximumItems}",
                    )
                }
                children.forEachIndexed { index, child ->
                    val node = child as? JsonObject
                        ?: throw ContentInvalid("$path[$index]", "must be a node")
                    if (node.stringOrNull("t") == null) {
                        throw ContentInvalid(
                            "$path[$index]",
                            "node missing discriminator t",
                        )
                    }
                }
            }
            ExtensionValueSchema.ActionDescriptorValue -> {
                val descriptor = value as? JsonObject
                    ?: invalid("must be an ActionDescriptor")
                validateAction(
                    descriptor,
                    path,
                    memberName ?: "extension.action",
                    ctx,
                    ownerId,
                )
            }
            ExtensionValueSchema.SwipeSideValue -> {
                val side = value as? JsonObject ?: invalid("must be a swipe side")
                // The side's trigger hook is keyed by its member name.
                val sideKey = memberName?.takeIf { it == "swipe_start" || it == "swipe_end" }
                    ?: invalid("only swipe_start or swipe_end may carry a swipe side")
                validateSwipeSide(side, path, sideKey, ctx)
            }
        }
    }

    /**
     * Validate a renderer-installed, controlled single-selection contract.
     * The rule carries every member name; this generic wire code intentionally
     * does not know the extension or node type that requested it.
     */
    private fun validateSelectionOptions(
        node: JsonObject,
        path: String,
        rule: SelectionOptionsRule,
    ) {
        val optionsPath = "$path.${rule.optionsMember}"
        val options = node.arrOrNull(rule.optionsMember)
            ?: throw ContentInvalid(optionsPath, "must be an array")
        if (options.isEmpty())
            throw ContentInvalid(optionsPath, "must be non-empty")

        val baseMembers = setOf(rule.labelMember, rule.valueMember)
        val requiredMembers = baseMembers + rule.requiredOptionMembers.keys
        val optionMembers = requiredMembers + rule.optionalOptionMembers.keys
        val values = mutableSetOf<String>()
        for (index in options.indices) {
            val optionPath = "$optionsPath[$index]"
            val option = options[index] as? JsonObject
                ?: throw ContentInvalid(optionPath, "must be an object")
            option.keys.firstOrNull { it !in optionMembers }?.let { member ->
                throw ContentInvalid("$optionPath.$member", "unknown option member")
            }
            if (!option.keys.containsAll(baseMembers))
                throw ContentInvalid(
                    optionPath,
                    "needs ${rule.labelMember} and ${rule.valueMember}",
                )
            requiredMembers.firstOrNull { it !in option }?.let { member ->
                throw ContentInvalid("$optionPath.$member", "is required")
            }
            val label = option.stringOrNull(rule.labelMember)
            if (label.isNullOrEmpty())
                throw ContentInvalid(
                    "$optionPath.${rule.labelMember}",
                    "must be a non-empty string",
                )
            val value = option.stringOrNull(rule.valueMember)
            if (value.isNullOrEmpty())
                throw ContentInvalid(
                    "$optionPath.${rule.valueMember}",
                    "must be a non-empty string",
                )
            if (!values.add(value))
                throw ContentInvalid(
                    "$optionPath.${rule.valueMember}",
                    "duplicate option value",
                )
            for ((member, fieldType) in
                rule.requiredOptionMembers + rule.optionalOptionMembers) {
                if (member in option) {
                    validateSelectionOptionMember(
                        option.getValue(member),
                        "$optionPath.$member",
                        fieldType,
                    )
                }
            }
        }

        if (rule.selectionMember in node) {
            val selectionPath = "$path.${rule.selectionMember}"
            val selected = node.stringOrNull(rule.selectionMember)
                ?: throw ContentInvalid(selectionPath, "must be a string")
            if (selected !in values)
                throw ContentInvalid(selectionPath, "selected value not in options")
        }
    }

    /** Type-check one scalar member declared by renderer-owned option data. */
    private fun validateSelectionOptionMember(
        value: JsonElement,
        path: String,
        fieldType: String,
    ) {
        fun invalid(want: String): Nothing =
            throw ContentInvalid(path, "must be $want")
        when (fieldType) {
            "boolean" -> {
                val primitive = value as? kotlinx.serialization.json.JsonPrimitive
                if (primitive == null || primitive.isString ||
                    primitive.content.toBooleanStrictOrNull() == null) {
                    invalid("a boolean")
                }
            }
            "finite-number" -> {
                val number = value.asDoubleOrNull()
                if (number == null || !number.isFinite()) invalid("a finite number")
            }
            "integer" ->
                if (integralLongOrNull(value) == null) invalid("an integer")
            "integer-1-6" -> {
                val number = integralLongOrNull(value)
                if (number == null || number !in 1L..6L) invalid("an integer 1..6")
            }
            "non-empty-string" ->
                if (value.asStringOrNull().isNullOrEmpty()) {
                    invalid("a non-empty string")
                }
            "non-negative-integer" -> {
                val number = integralLongOrNull(value)
                if (number == null || number < 0L) invalid("a non-negative integer")
            }
            "positive-integer" -> {
                val number = integralLongOrNull(value)
                if (number == null || number < 1L) invalid("a positive integer")
            }
            "string" ->
                if (value.asStringOrNull() == null) invalid("a string")
            else -> error("unsupported selection option member type $fieldType")
        }
    }

    /** Validate a renderer-owned optional boolean with a direct-parent gate. */
    private fun validateTrueRequiresParent(
        node: JsonObject,
        path: String,
        parentType: String?,
        rule: TrueRequiresParentRule,
    ) {
        if (rule.member !in node) return
        val memberPath = "$path.${rule.member}"
        val enabled = node.boolOrNull(rule.member)
            ?: throw ContentInvalid(memberPath, "must be a boolean")
        if (enabled && parentType !in rule.parentTypes) {
            throw ContentInvalid(
                memberPath,
                "true requires a direct parent of type " +
                    rule.parentTypes.sorted().joinToString(" or "),
            )
        }
    }

    /** SPEC 17.3: a retained variant host is a small, closed, ordered set of
     * complete authored alternatives. Every content node is still reached by
     * the generic walk, and therefore spends the ordinary whole-snapshot
     * node/depth/action/aggregate budgets even while inactive. */
    private fun validateVariantHost(node: JsonObject, path: String, ctx: Ctx) {
        val variants = node.arrOrNull("variants")
            ?: throw ContentInvalid("$path.variants", "must be an array")
        if (variants.size !in 2..WireLimits.MAX_VARIANTS_PER_HOST)
            throw ContentInvalid("$path.variants",
                "must contain 2..${WireLimits.MAX_VARIANTS_PER_HOST} variants")
        val seen = mutableSetOf<String>()
        for (i in variants.indices) {
            val variant = variants[i] as? JsonObject
                ?: throw ContentInvalid("$path.variants[$i]", "must be an object")
            for (member in variant.keys)
                if (member != "value" && member != "content")
                    throw ContentInvalid("$path.variants[$i].$member",
                        "unknown variant member")
            val value = variant.stringOrNull("value")
            if (value == null || !IDENTIFIER.matches(value) ||
                value.toByteArray(Charsets.UTF_8).size > WireLimits.MAX_IDENTIFIER_OCTETS)
                throw ContentInvalid("$path.variants[$i].value",
                    "must be an identifier")
            if (!seen.add(value))
                throw ContentInvalid("$path.variants[$i].value",
                    "duplicate variant value")
            val content = variant.objOrNull("content")
                ?: throw ContentInvalid("$path.variants[$i].content", "must be a node")
            if (content.stringOrNull("t") == null)
                throw ContentInvalid("$path.variants[$i].content",
                    "node discriminator t required")
            validateRetainedContent(content, "$path.variants[$i].content", ctx)
        }
        val authored = node.stringOrNull("value")
        if (authored == null || authored !in seen)
            throw ContentInvalid("$path.value", "must name an authored variant")
    }

    /**
     * Retention must not multiply mutable state or editor sessions: those
     * lifecycles are defined for the visible tree, while all alternatives are
     * deliberately kept composed. Nested hosts are prohibited as well, which
     * keeps one local switch to one bounded selection boundary.
     */
    private fun validateRetainedContent(value: JsonElement, path: String, ctx: Ctx) {
        when (value) {
            is JsonArray -> value.forEachIndexed { index, child ->
                validateRetainedContent(child, "$path[$index]", ctx)
            }
            is JsonObject -> {
                value.stringOrNull("t")?.let { t ->
                    when {
                        t == "variant_host" -> throw ContentInvalid(path,
                            "nested variant_host is prohibited")
                        t == "editor" -> throw ContentInvalid(path,
                            "editor is prohibited in retained variant content")
                        ctx.nodeVocabulary.isStateful(t, value) -> throw ContentInvalid(path,
                            "stateful nodes are prohibited in retained variant content")
                    }
                }
                for ((member, child) in value)
                    if (member !in OPAQUE_NODE_WALK_MEMBERS)
                        validateRetainedContent(child, "$path.$member", ctx)
            }
            else -> Unit
        }
    }

    private fun variantValues(host: JsonObject): Set<String> =
        host.arrOrNull("variants")?.mapNotNull {
            (it as? JsonObject)?.stringOrNull("value")
        }?.toSet() ?: emptySet()

    // ------------------------------------------- per-type deep rules (17.x)

    /** SPEC 17.4: single_line prohibits U+000A in authored values. */
    private fun validateSingleLineValue(node: JsonObject, path: String) {
        val text = node["value"]?.asStringOrNull()
        if (node.boolOr("single_line") && text != null && '\n' in text)
            throw ContentInvalid("$path.value", "single_line value contains U+000A")
    }

    /** SPEC 17.4: line counts are positive, min ≤ max after defaults, and
     * single_line:true requires both to equal 1. */
    private fun validateLineCounts(node: JsonObject, path: String) {
        validatePositiveInt(node, "min_lines", path)
        validatePositiveInt(node, "max_lines", path)
        // Compared as Long, never narrowed to Int. Pre-swap these read as
        // org.json Numbers and `toInt()` TRUNCATED the low 32 bits, so a
        // max_lines of 2^32 wrapped to 0 and made every min > max; routing the
        // same value through a Double instead would CLAMP to Int.MAX_VALUE and
        // invert that answer. Both are narrowing artifacts, not the rule —
        // §17.4 says min <= max — so the comparison is done at the width the
        // wire actually carries (the T1 parser bounds integers at 2^53-1).
        // C3 records this as a deliberate outcome change on absurd input:
        // values above 2^31 were previously judged by wraparound.
        val authoredMin = integralLongOrNull(node["min_lines"])
        val authoredMax = integralLongOrNull(node["max_lines"])
        val singleLine = node.boolOr("single_line")
        val editor = node.reqString("t") == "editor"
        val textInputDefaultMin =
            TEXT_INPUT_CONTRACT.lineCounts.textInputDefaultMin.toLong()
        val min = authoredMin ?: if (editor && !singleLine) 3L else textInputDefaultMin
        val max = authoredMax ?: when {
            singleLine -> TEXT_INPUT_CONTRACT.lineCounts.singleLineValue.toLong()
            editor -> Long.MAX_VALUE
            else -> min
        }
        val singleLineValue = TEXT_INPUT_CONTRACT.lineCounts.singleLineValue.toLong()
        if (singleLine && (min != singleLineValue || max != singleLineValue))
            throw ContentInvalid(path, "single_line requires line counts of 1")
        if (min > max)
            throw ContentInvalid(path, "min_lines must not exceed max_lines")
    }

    private fun validatePositiveInt(node: JsonObject, member: String, path: String) {
        if (member !in node) return
        val n = node[member]?.asDoubleOrNull()
        if (n == null || n != Math.floor(n) || n < 1)
            throw ContentInvalid("$path.$member", "must be a positive integer")
    }

    private fun validateIntRange(node: JsonObject, member: String, lo: Int, hi: Int, path: String) {
        if (member !in node) return
        val n = node[member]?.asDoubleOrNull()
        if (n == null || n != Math.floor(n) || n < lo || n > hi)
            throw ContentInvalid("$path.$member", "must be an integer $lo..$hi")
    }

    /** SPEC 17.2: a RichSpan MUST contain text: string, and its optional
     * scale is a number 0.5..2.0 (amendment #201). Every RichSpan in the
     * document — rich_text spans and table-cell spans alike — spends the
     * SPEC 4.5 aggregate max_rich_spans allowance. */
    private fun validateSpans(spans: JsonElement?, path: String, ctx: Ctx) {
        val arr = spans as? JsonArray
            ?: throw ContentInvalid(path, "must be an array of spans")
        ctx.richSpans += arr.size
        if (ctx.richSpans > ctx.maxRichSpans)
            throw ContentInvalid(path, "exceeds max_rich_spans")
        for (i in arr.indices) {
            val span = arr[i] as? JsonObject
                ?: throw ContentInvalid("$path[$i]", "must be a span object")
            if (span.stringOrNull("text") == null)
                throw ContentInvalid("$path[$i].text", "span text must be a string")
            // Amendment #201: scale multiplies the run's font size, 0.5..2.0.
            if ("scale" in span) {
                val scale = (span["scale"] as? JsonPrimitive)
                    ?.takeUnless { it.isString }?.content?.toDoubleOrNull()
                if (scale == null || scale.isNaN() || scale < 0.5 || scale > 2.0)
                    throw ContentInvalid("$path[$i].scale", "span scale must be a number 0.5..2.0")
            }
        }
    }

    /** SPEC 17.3: tabs arrays pair 1:1 and are non-empty; TabItem needs a
     * label; initial indexes the common count. */
    private fun validateTabs(node: JsonObject, path: String) {
        val items = node.arrOrNull("items")
            ?: throw ContentInvalid("$path.items", "items must be an array")
        val children = node.arrOrNull("children")
            ?: throw ContentInvalid("$path.children", "children must be an array")
        if (items.size == 0 || items.size != children.size)
            throw ContentInvalid(path, "items and children must have equal non-zero length")
        for (i in items.indices) {
            val item = items[i] as? JsonObject
                ?: throw ContentInvalid("$path.items[$i]", "must be a TabItem object")
            if (item.stringOrNull("label") == null)
                throw ContentInvalid("$path.items[$i].label", "TabItem label must be a string")
            // SPEC 17.3: content replaces the tab's drawn face (label stays
            // the accessibility name); selected_content is the face while
            // selected and rides on content.
            if ("selected_content" in item && "content" !in item)
                throw ContentInvalid("$path.items[$i]",
                    "selected_content needs content")
            for (k in listOf("content", "selected_content")) {
                if (k in item && item.objOrNull(k)?.stringOrNull("t") == null)
                    throw ContentInvalid("$path.items[$i].$k", "must be a node")
            }
        }
        node.objOrNull("indicator")?.let { ind ->
            val kind = ind.stringOrNull("kind")
            if (kind != "underline" && kind != "outline")
                throw ContentInvalid("$path.indicator.kind",
                    "must be underline or outline")
        }
        if ("initial" in node) {
            val init = node["initial"]?.asDoubleOrNull()
            if (init == null || init != Math.floor(init) ||
                init < 0 || init >= items.size)
                throw ContentInvalid("$path.initial", "must index the item count")
        }
    }

    /** SPEC 17.3: a controlled tab selector has no children; its authored
     * selected index names one non-empty TabItem and changes only by snapshot. */
    private fun validateTabSelector(node: JsonObject, path: String) {
        val items = node.arrOrNull("items")
            ?: throw ContentInvalid("$path.items", "items must be an array")
        if (items.isEmpty())
            throw ContentInvalid("$path.items", "must be non-empty")
        for (i in items.indices) {
            val item = items[i] as? JsonObject
                ?: throw ContentInvalid("$path.items[$i]", "must be a TabItem object")
            if (item.stringOrNull("label") == null)
                throw ContentInvalid("$path.items[$i].label", "TabItem label must be a string")
            if ("selected_content" in item && "content" !in item)
                throw ContentInvalid("$path.items[$i]", "selected_content needs content")
            for (member in listOf("content", "selected_content")) {
                if (member in item && item.objOrNull(member)?.stringOrNull("t") == null)
                    throw ContentInvalid("$path.items[$i].$member", "must be a node")
            }
        }
        val selected = integralLongOrNull(node["selected"])
        if (selected == null || selected < 0 || selected >= items.size)
            throw ContentInvalid("$path.selected", "must index the item count")
        node.objOrNull("indicator")?.let { indicator ->
            val kind = indicator.stringOrNull("kind")
            if (kind != "underline" && kind != "outline")
                throw ContentInvalid("$path.indicator.kind", "must be underline or outline")
        }
    }

    /** SPEC 17.3: an unknown TableRow kind is invalid; data/header cells MUST
     * contain spans (RichSpan[]); aligns entries are start|center|end. */
    private fun validateTable(node: JsonObject, path: String, ctx: Ctx) {
        val rows = node.arrOrNull("rows")
            ?: throw ContentInvalid("$path.rows", "rows must be an array")
        for (i in rows.indices) {
            val row = rows[i] as? JsonObject
                ?: throw ContentInvalid("$path.rows[$i]", "must be a TableRow object")
            when (row["kind"]?.asStringOrNull()) {
                "rule" -> Unit
                "data", "header" -> {
                    val cells = row.arrOrNull("cells")
                        ?: throw ContentInvalid("$path.rows[$i].cells", "must be an array")
                    // SPEC 4.5: max_table_cells is an aggregate count across
                    // the document, spent by data and header cells.
                    ctx.tableCells += cells.size
                    if (ctx.tableCells > ctx.maxTableCells)
                        throw ContentInvalid("$path.rows[$i].cells", "exceeds max_table_cells")
                    for (j in cells.indices) {
                        val cell = cells[j] as? JsonObject
                            ?: throw ContentInvalid("$path.rows[$i].cells[$j]", "must be a cell object")
                        validateSpans(cell["spans"], "$path.rows[$i].cells[$j].spans", ctx)
                    }
                }
                else -> throw ContentInvalid("$path.rows[$i].kind", "unknown table row kind")
            }
        }
        node.arrOrNull("aligns")?.let { aligns ->
            for (i in aligns.indices)
                if (!aligns[i].isOneOf(setOf("start", "center", "end")))
                    throw ContentInvalid("$path.aligns[$i]", "must be start|center|end")
        }
    }

    /** SPEC 17.5: every ChartPoint is finite numeric x/y; y_range is a
     * two-number [min,max] with min < max; height is positive. */
    private fun validateChart(node: JsonObject, path: String, ctx: Ctx) {
        val series = node.arrOrNull("series")
            ?: throw ContentInvalid("$path.series", "series must be an array")
        var totalPoints = 0L
        for (i in series.indices) {
            val s = series[i] as? JsonObject
                ?: throw ContentInvalid("$path.series[$i]", "must be a series object")
            val points = s.arrOrNull("points")
                ?: throw ContentInvalid("$path.series[$i].points", "points must be an array")
            // SPEC 4.5: max_chart_points bounds the total across all series.
            totalPoints += points.size
            if (totalPoints > ctx.maxChartPoints)
                throw ContentInvalid("$path.series", "exceeds max_chart_points")
            for (j in points.indices) {
                val p = points[j] as? JsonObject
                    ?: throw ContentInvalid("$path.series[$i].points[$j]", "must be a point object")
                for (coord in listOf("x", "y")) {
                    val v = p[coord]?.asDoubleOrNull()
                    if (v == null || v.isNaN() || v.isInfinite())
                        throw ContentInvalid("$path.series[$i].points[$j].$coord",
                            "must be a finite number")
                }
            }
        }
        node.arrOrNull("y_range")?.let { r ->
            // getOrNull, not [0]: org.json's opt(i) answered null past the end
            // of the array, where a JsonArray index throws. The length check
            // below still runs on the same short arrays it did before.
            val lo = r.getOrNull(0)?.asDoubleOrNull()
            val hi = r.getOrNull(1)?.asDoubleOrNull()
            if (r.size != 2 || lo == null || hi == null || !(lo < hi))
                throw ContentInvalid("$path.y_range", "must be [min, max] with min < max")
        }
        if ("height" in node) {
            val h = node["height"]?.asDoubleOrNull()
            if (h == null || h.isNaN() || h <= 0)
                throw ContentInvalid("$path.height", "must be positive")
        }
    }

    /** SPEC 17.5: canvas dims are positive; KNOWN ops carry their closed
     * shape's required finite members (an unknown op is skipped at render,
     * never rejected); path points are exactly {x, y}. */
    private fun validateCanvas(node: JsonObject, path: String, ctx: Ctx) {
        for (dim in listOf("width", "height")) {
            val v = node[dim]?.asDoubleOrNull()
            if (v == null || v.isNaN() || v <= 0)
                throw ContentInvalid("$path.$dim", "must be positive")
        }
        val ops = node.arrOrNull("ops")
            ?: throw ContentInvalid("$path.ops", "ops must be an array")
        // SPEC 4.5: max_canvas_ops bounds the op count (unknown ops still count).
        if (ops.size.toLong() > ctx.maxCanvasOps)
            throw ContentInvalid("$path.ops", "exceeds max_canvas_ops")
        for (i in ops.indices) {
            val op = ops[i] as? JsonObject
                ?: throw ContentInvalid("$path.ops[$i]", "must be an op object")
            val kind = op.stringOrNull("op")
                ?: throw ContentInvalid("$path.ops[$i].op", "op discriminator required")
            val required = CANVAS_OPS[kind] ?: continue // unknown op: render-skip
            for (m in required) {
                if (m !in op)
                    throw ContentInvalid("$path.ops[$i]", "$kind missing required $m")
                if (m != "points" && m != "text") {
                    val v = op[m]?.asDoubleOrNull()
                    if (v == null || v.isNaN() || v.isInfinite())
                        throw ContentInvalid("$path.ops[$i].$m", "must be a finite number")
                }
            }
            if (kind == "path") {
                val pts = op.arrOrNull("points")
                    ?: throw ContentInvalid("$path.ops[$i].points", "must be an array")
                for (j in pts.indices) {
                    val p = pts[j] as? JsonObject
                        ?: throw ContentInvalid("$path.ops[$i].points[$j]", "must be {x, y}")
                    for (coord in listOf("x", "y")) {
                        val v = p[coord]?.asDoubleOrNull()
                        if (v == null || v.isNaN() || v.isInfinite())
                            throw ContentInvalid("$path.ops[$i].points[$j].$coord",
                                "must be a finite number")
                    }
                }
            }
            // SPEC 17.5: rect widths/heights, circle radii, stroke widths, and
            // a line op's width are non-negative.
            val nonNegative = when (kind) {
                "rect" -> listOf("width", "height", "stroke_width")
                "circle" -> listOf("radius", "stroke_width")
                "line" -> listOf("width")
                else -> listOf("stroke_width")
            }
            for (m in nonNegative) {
                if (m in op) {
                    val v = op[m]?.asDoubleOrNull()
                    if (v == null || v.isNaN() || v < 0)
                        throw ContentInvalid("$path.ops[$i].$m", "must be non-negative")
                }
            }
        }
    }

    /**
     * SPEC 17.5: validate calendar bounds, the closed mark shape, and the
     * presentation-only day-style map. Date ordering is lexical because every
     * accepted value is zero-padded ISO form.
     */
    private fun validateMonthGrid(node: JsonObject, path: String) {
        val month = node.stringOrNull("month")
        if (month == null || !YYYY_MM.matches(month))
            throw ContentInvalid("$path.month", "must be YYYY-MM")
        for (m in listOf("min_month", "max_month")) {
            node[m]?.let {
                val s = it.asStringOrNull()
                if (s == null || !YYYY_MM.matches(s))
                    throw ContentInvalid("$path.$m", "must be YYYY-MM")
            }
        }
        val lo = node.stringOrNull("min_month")
        val hi = node.stringOrNull("max_month")
        if (lo != null && hi != null && lo > hi)
            throw ContentInvalid(path, "min_month must not follow max_month")
        node["selected"]?.let {
            val s = it.asStringOrNull()
            if (s == null || !YYYY_MM_DD.matches(s))
                throw ContentInvalid("$path.selected", "must be YYYY-MM-DD")
        }
        for (m in listOf("min_date", "max_date", "range_start", "range_end")) {
            node[m]?.let {
                val s = it.asStringOrNull()
                if (s == null || !YYYY_MM_DD.matches(s))
                    throw ContentInvalid("$path.$m", "must be YYYY-MM-DD")
            }
        }
        val minDate = node.stringOrNull("min_date")
        val maxDate = node.stringOrNull("max_date")
        if (minDate != null && maxDate != null && minDate > maxDate)
            throw ContentInvalid(path, "min_date must not follow max_date")

        if ("disabled_weekdays" in node) {
            val weekdays = node.arrOrNull("disabled_weekdays")
                ?: throw ContentInvalid("$path.disabled_weekdays", "must be an array")
            val distinct = mutableSetOf<Long>()
            for (i in weekdays.indices) {
                val day = integralLongOrNull(weekdays[i])
                if (day == null || day !in 0L..6L)
                    throw ContentInvalid("$path.disabled_weekdays[$i]", "must be an integer 0..6")
                if (!distinct.add(day))
                    throw ContentInvalid("$path.disabled_weekdays[$i]", "must be distinct")
            }
        }

        val rangeStart = node.stringOrNull("range_start")
        val rangeEnd = node.stringOrNull("range_end")
        if ((rangeStart == null) != (rangeEnd == null))
            throw ContentInvalid(path, "range_start and range_end must appear together")
        if (rangeStart != null && rangeEnd != null && rangeStart > rangeEnd)
            throw ContentInvalid(path, "range_start must not follow range_end")
        if (rangeStart != null && "selected" in node)
            throw ContentInvalid(path, "range is mutually exclusive with selected")

        if ("marks" in node) {
            val marks = node.objOrNull("marks")
                ?: throw ContentInvalid("$path.marks", "must be an object")
            for ((key, value) in marks) {
                if (!YYYY_MM_DD.matches(key))
                    throw ContentInvalid("$path.marks.$key", "keys must be YYYY-MM-DD")
                val mark = value as? JsonObject
                    ?: throw ContentInvalid("$path.marks.$key", "must be an object")
                val unknown = mark.keys - setOf("dots", "color")
                if (unknown.isNotEmpty())
                    throw ContentInvalid("$path.marks.$key", "unknown member ${unknown.sorted().first()}")
                val dots = mark["dots"]?.asDoubleOrNull()
                if (dots == null || dots != Math.floor(dots) || dots < 0 || dots > 3)
                    throw ContentInvalid("$path.marks.$key.dots", "must be an integer 0..3")
                if ("color" in mark && mark.stringOrNull("color") == null)
                    throw ContentInvalid("$path.marks.$key.color", "must be a Color string")
            }
        }

        if ("day_styles" in node) {
            val styles = node.objOrNull("day_styles")
                ?: throw ContentInvalid("$path.day_styles", "must be an object")
            for ((key, value) in styles) {
                if (!YYYY_MM_DD.matches(key))
                    throw ContentInvalid("$path.day_styles.$key", "keys must be YYYY-MM-DD")
                val style = value as? JsonObject
                    ?: throw ContentInvalid("$path.day_styles.$key", "must be an object")
                if (style.keys != setOf("background", "foreground"))
                    throw ContentInvalid("$path.day_styles.$key",
                        "must contain exactly background and foreground")
                for (member in listOf("background", "foreground")) {
                    if (style.stringOrNull(member) == null)
                        throw ContentInvalid("$path.day_styles.$key.$member",
                            "must be a Color string")
                }
            }
        }
    }

    /**
     * SPEC 17.7: editor.toolbar is a registered identifier (profile-features
     * gating happens at the engine's profile check) or an array of
     * ToolbarItems: label or icon, exactly one primary operation, `menu` of
     * non-menu items, `long_press` with one operation (including a one-level
     * `menu` of non-menu items, without nested `long_press`), and `placement`,
     * `bar`, and `context` from their closed sets. An unrecognized `line`
     * VALUE is a render no-op, never a reject. A `command` op requires a
     * synchronized editor (document present).
     */
    private fun validateToolbar(toolbar: JsonElement?, path: String, hasDocument: Boolean) {
        val named = toolbar?.asStringOrNull()
        if (named != null) {
            if (!IDENTIFIER.matches(named))
                throw ContentInvalid(path, "must be a toolbar identifier or item array")
            return
        }
        val items = toolbar as? JsonArray
            ?: throw ContentInvalid(path, "must be a toolbar identifier or item array")
        for (i in items.indices)
            validateToolbarItem(items[i] as? JsonObject
                ?: throw ContentInvalid("$path[$i]", "must be a ToolbarItem object"),
                "$path[$i]", hasDocument, allowMenu = true, allowLongPress = true)
    }

    private fun validateToolbarItem(item: JsonObject, path: String,
                                    hasDocument: Boolean, allowMenu: Boolean,
                                    allowLongPress: Boolean = false,
                                    // SPEC 17.7: `long_press` is an operation
                                    // object, not a labeled button, so it
                                    // requires no top-level label/icon.
                                    isLongPress: Boolean = false) {
        if (!isLongPress && "label" !in item && "icon" !in item)
            throw ContentInvalid(path, "ToolbarItem needs label or icon")
        val ops = TOOLBAR_OPS.filter { it in item }
        if (ops.size != 1)
            throw ContentInvalid(path, "exactly one primary operation required")
        val op = ops.single()
        if (op == "menu" && !allowMenu)
            throw ContentInvalid(path, "menu items must carry non-menu operations")
        when (op) {
            "menu" -> {
                val sub = item.arrOrNull("menu")
                    ?: throw ContentInvalid("$path.menu", "must be an array of items")
                for (j in sub.indices)
                    validateToolbarItem(sub[j] as? JsonObject
                        ?: throw ContentInvalid("$path.menu[$j]", "must be a ToolbarItem"),
                        "$path.menu[$j]", hasDocument, allowMenu = false, allowLongPress = false)
            }
            "command" -> {
                val c = item.stringOrNull("command")
                if (c == null || !IDENTIFIER.matches(c))
                    throw ContentInvalid("$path.command", "must be an identifier")
                // SPEC 17.4: a toolbar command requires document.
                if (!hasDocument)
                    throw ContentInvalid("$path.command", "command requires document")
            }
            "snippet" -> {
                val snippet = item.stringOrNull("snippet")
                    ?: throw ContentInvalid("$path.snippet", "must be a string")
                // SPEC 17.7 (amendment #61): at most one ${input:...} token.
                if (INPUT_TOKEN.findAll(snippet).count() > 1)
                    throw ContentInvalid("$path.snippet",
                        "at most one \${input:...} token per snippet")
            }
            "line" -> if (item.stringOrNull("line") == null)
                throw ContentInvalid("$path.line", "must be a string")
            // on_tap descriptors are validated by the generic walk.
        }
        if ("placement" in item && !item["placement"].isOneOf(TOOLBAR_PLACEMENTS))
            throw ContentInvalid("$path.placement", "must be cursor|line-start|block")
        if ("bar" in item && !item["bar"].isOneOf(TOOLBAR_BARS))
            throw ContentInvalid("$path.bar", "must be top|bottom")
        if ("context" in item && !item["context"].isOneOf(TOOLBAR_CONTEXTS))
            throw ContentInvalid("$path.context", "must be heading|list|outline|table|selection")
        if ("long_press" in item) {
            if (!allowLongPress)
                throw ContentInvalid("$path.long_press", "long_press must not be nested")
            val lp = item.objOrNull("long_press")
                ?: throw ContentInvalid("$path.long_press", "must be an object")
            validateToolbarItem(lp, "$path.long_press", hasDocument,
                allowMenu = true, allowLongPress = false, isLongPress = true)
        }
    }

    private fun validateSwipeSide(side: JsonObject, path: String, sideKey: String, ctx: Ctx) {
        fun validateSwipeAction(action: JsonObject, actionPath: String): String {
            val allowed = SWIPE_ACTION_REQUIRED + SWIPE_ACTION_OPTIONAL
            for (member in action.keys) {
                if (member !in allowed)
                    throw ContentInvalid(
                        "$actionPath.$member",
                        "unknown SwipeAction member",
                    )
            }
            for (member in SWIPE_ACTION_REQUIRED) {
                if (member !in action)
                    throw ContentInvalid(actionPath, "missing required $member")
            }
            val label = action.stringOrNull("label")
            if (label == null || label.isEmpty())
                throw ContentInvalid("$actionPath.label", "must be a non-empty string")
            if ("icon" in action) {
                val icon = action.stringOrNull("icon")
                if (icon == null || !IDENTIFIER.matches(icon) ||
                    icon.toByteArray(Charsets.UTF_8).size >
                        WireLimits.MAX_IDENTIFIER_OCTETS)
                    throw ContentInvalid("$actionPath.icon", "must be an identifier")
            }
            if ("color" in action && action.stringOrNull("color") == null)
                throw ContentInvalid("$actionPath.color", "must be a Color string")
            val trigger = action.objOrNull("on_trigger")
                ?: throw ContentInvalid(
                    "$actionPath.on_trigger",
                    "must be an ActionDescriptor",
                )
            if ("action" !in trigger)
                throw ContentInvalid(
                    "$actionPath.on_trigger",
                    "swipe hooks require a remote action",
                )
            validateAction(
                trigger,
                "$actionPath.on_trigger",
                "$sideKey.on_trigger",
                ctx,
            )
            return label
        }

        if ("actions" !in side) {
            val allowed = LEGACY_SWIPE_REQUIRED + LEGACY_SWIPE_OPTIONAL
            for (member in side.keys) {
                if (member !in allowed)
                    throw ContentInvalid("$path.$member", "unknown legacy swipe member")
            }
            validateSwipeAction(side, path)
            return
        }

        val allowed = RICH_SWIPE_REQUIRED + RICH_SWIPE_OPTIONAL
        for (member in side.keys) {
            if (member !in allowed)
                throw ContentInvalid("$path.$member", "unknown rich swipe member")
        }
        val actions = side.arrOrNull("actions")
            ?: throw ContentInvalid("$path.actions", "must be an array")
        if (actions.isEmpty() || actions.size > MAX_SWIPE_ACTIONS_PER_SIDE)
            throw ContentInvalid(
                "$path.actions",
                "must contain 1..$MAX_SWIPE_ACTIONS_PER_SIDE actions",
            )
        if ("commit" in side && side.boolOrNull("commit") == null)
            throw ContentInvalid("$path.commit", "must be a boolean")
        if (side.boolOr("commit") && actions.size > SWIPE_COMMIT_MAX_ACTIONS)
            throw ContentInvalid(
                "$path.commit",
                "deep commit supports at most $SWIPE_COMMIT_MAX_ACTIONS actions",
            )
        // Amendment #207: a popup side never displaces the item, so it has
        // no deeper travel to commit on.
        if ("presentation" in side) {
            val presentation = side.stringOrNull("presentation")
            if (presentation == null || presentation !in ENUMS.getValue("swipe.presentation"))
                throw ContentInvalid("$path.presentation", "not in enums.swipe.presentation")
            if (presentation == "popup" && side.boolOr("commit"))
                throw ContentInvalid("$path.commit", "a popup side cannot commit")
        }
        val labels = mutableSetOf<String>()
        actions.forEachIndexed { index, element ->
            val action = element as? JsonObject
                ?: throw ContentInvalid("$path.actions[$index]", "must be a SwipeAction")
            val label = validateSwipeAction(action, "$path.actions[$index]")
            if (!labels.add(label))
                throw ContentInvalid(
                    "$path.actions[$index].label",
                    "duplicate swipe action label",
                )
        }
    }

    /** SPEC 14.1-14.3: the discriminated ActionDescriptor schema. */
    private fun validateAction(
        obj: JsonObject,
        path: String,
        hook: String,
        ctx: Ctx,
        ownerId: String? = null,
    ) {
        val hasAction = "action" in obj
        val hasBuiltin = "builtin" in obj
        if (hasAction == hasBuiltin)
            throw ContentInvalid(path, "exactly one of action/builtin")
        val row: ActionRow
        if (hasAction) {
            row = ACTION_SCHEMA.getValue("remote")
            val name = obj.stringOrNull("action")
                ?: throw ContentInvalid("$path.action", "must be a string")
            if ('.' !in name)
                throw ContentInvalid("$path.action", "action names contain a dot")
            // `opt(k) ?: DEFAULT`: only an ABSENT member took the default —
            // org.json's opt handed back its NULL sentinel for an explicit
            // JSON null, which then failed the whitelist. Preserved, and note
            // it differs from validateNotificationAction above, whose
            // optString read folded null INTO the default. A present
            // non-string still fails either way.
            val policy = if ("when_offline" in obj) obj.stringOrNull("when_offline")
                         else OFFLINE_DEFAULT
            if (policy == null || policy !in OFFLINE_POLICIES)
                throw ContentInvalid("$path.when_offline", "unknown offline policy")
            if (policy == "wake" && !ctx.offlineWakeGranted)
                throw ContentInvalid(
                    "$path.when_offline",
                    "wake requires the offline.wake grant",
                )
            if (policy in setOf("queue", "wake") && "ttl_s" !in obj)
                throw ContentInvalid(path, "$policy requires ttl_s")
            if (policy == "drop" && ("ttl_s" in obj || "dedupe" in obj))
                throw ContentInvalid(path, "ttl_s/dedupe are invalid for drop")
            // SPEC 14.1: ttl_s is an integer 1..604800. Validating it here
            // makes the queue-admission integer read at dispatch time total.
            // Read as binary64: `ttl_s: 60.0` is accepted traffic today
            // (PreSwapNumberTest), and the floor test IS the integrality rule.
            if ("ttl_s" in obj) {
                val d = obj["ttl_s"]?.asDoubleOrNull()
                    ?: throw ContentInvalid("$path.ttl_s", "must be an integer 1..604800")
                if (d != Math.floor(d) || d.isInfinite() || d < 1.0 || d > 604800.0)
                    throw ContentInvalid("$path.ttl_s", "must be an integer 1..604800")
            }
            // SPEC 14.1 (amendment #168): confirm is a non-empty string, or
            // the object form {text, title?, icon?, confirm_label?,
            // dismiss_label?} — the face of the parked confirmation.
            if ("confirm" in obj)
                validateConfirm(obj["confirm"], "$path.confirm")
            if ("open_surface" in obj) {
                val target = obj.stringOrNull("open_surface")
                if (target == null || !APP_SURFACE_ID.matches(target) ||
                    target.toByteArray(Charsets.UTF_8).size > 128)
                    throw ContentInvalid("$path.open_surface", "must be an app Surface ID")
                if (ctx.advertisedFeatures != null &&
                    "action.open_surface" !in ctx.advertisedFeatures)
                    throw ContentInvalid("$path.open_surface",
                        "action.open_surface not valid in this context")
            }
            // SPEC 14.3: a remote descriptor on a value-producing hook MUST
            // NOT author the member the Companion injects.
            INJECTED_MEMBERS[hook]?.let { injected ->
                obj.objOrNull("args")?.let { args ->
                    for (m in injected)
                        if (m in args)
                            throw ContentInvalid("$path.args.$m",
                                "conflicts with the value injected by $hook")
                }
            }
        } else {
            val name = obj.stringOrNull("builtin")
                ?: throw ContentInvalid("$path.builtin", "must be a string")
            // SPEC 14.2: an unknown builtin rejects the containing document.
            row = ACTION_SCHEMA[name]
                ?: throw ContentInvalid("$path.builtin", "unknown builtin $name")
            // SPEC 14.2 (LD-17): a builtin not advertised for THIS target is an
            // invalid context and rejects the document — a builtin does not
            // degrade the way an unadvertised node type does. Emacs MUST NOT
            // emit one absent from surface_profiles.<target>.builtins.
            if (ctx.advertisedBuiltins != null && name !in ctx.advertisedBuiltins)
                throw ContentInvalid("$path.builtin", "builtin $name not valid in this context")
            when (name) {
                "surface.open" -> {
                    val target = obj.stringOrNull("surface")
                    if (target == null || !APP_SURFACE_ID.matches(target) ||
                        target.toByteArray(Charsets.UTF_8).size > 128)
                        throw ContentInvalid("$path.surface", "must be an app Surface ID")
                }
                "variant.switch" -> {
                    val id = obj.stringOrNull("id")
                    if (id == null || !IDENTIFIER.matches(id) ||
                        id.toByteArray(Charsets.UTF_8).size > WireLimits.MAX_IDENTIFIER_OCTETS)
                        throw ContentInvalid("$path.id", "must be a node identifier")
                    val requested = if ("value" in obj) {
                        val value = obj.stringOrNull("value")
                        if (value == null || !IDENTIFIER.matches(value) ||
                            value.toByteArray(Charsets.UTF_8).size >
                                WireLimits.MAX_IDENTIFIER_OCTETS)
                            throw ContentInvalid("$path.value", "must be an identifier")
                        value
                    } else null
                    ctx.variantRefs.add(Triple(path, id, requested))
                }
                "uri.open" -> {
                    val uri = obj.stringOrNull("uri")
                    if (uri == null || !validUriOpenTarget(uri))
                        throw ContentInvalid("$path.uri", "must be a URI in enums.uri.scheme")
                }
            }
        }
        // SPEC 14.1: capture_fields is an array of distinct widget IDs no
        // longer than max_capture_fields; each is resolved against the
        // document's stateful nodes after the whole walk (see captureRefs).
        if ("capture_fields" in obj) {
            val cf = obj.arrOrNull("capture_fields")
                ?: throw ContentInvalid("$path.capture_fields", "must be an array")
            if (cf.size.toLong() > ctx.maxCaptureFields)
                throw ContentInvalid("$path.capture_fields", "exceeds max_capture_fields")
            val names = mutableListOf<String>()
            val seen = mutableSetOf<String>()
            for (i in cf.indices) {
                val nm = cf[i].asStringOrNull()
                    ?: throw ContentInvalid("$path.capture_fields[$i]", "must be a widget ID")
                if (!seen.add(nm))
                    throw ContentInvalid("$path.capture_fields[$i]", "duplicate capture field")
                names.add(nm)
            }
            ctx.captureRefs.add(CaptureRef(path, names, obj, hook, ownerId))
        }
        for (req in row.required)
            if (req != "builtin" && req !in obj)
                throw ContentInvalid(path, "action missing required $req")
        for (key in obj.keys)
            if (key !in row.required && key !in row.optional && key != "builtin"
                && key != "action")
                throw ContentInvalid("$path.$key", "unknown action member")
    }

    /** SPEC 14.1 (amendment #168): `confirm` is a non-empty string or the
     * authored face {text, title?, icon?, confirm_label?, dismiss_label?}.
     * A bare string is equivalent to {text}; an unknown face member rejects
     * exactly as an unknown descriptor member does. */
    private fun validateConfirm(c: JsonElement?, path: String) {
        val face = c as? JsonObject
        if (face == null) {
            val s = c?.asStringOrNull()
            if (s == null || s.isEmpty())
                throw ContentInvalid(path,
                    "must be a non-empty string or a confirm object")
            return
        }
        for (k in face.keys)
            if (k !in CONFIRM_MEMBERS)
                throw ContentInvalid("$path.$k", "unknown confirm member")
        val text = face.stringOrNull("text")
        if (text == null || text.isEmpty())
            throw ContentInvalid("$path.text", "must be a non-empty string")
        for (m in listOf("title", "confirm_label", "dismiss_label"))
            if (m in face && face.stringOrNull(m) == null)
                throw ContentInvalid("$path.$m", "must be a string")
        if ("icon" in face) {
            val icon = face.stringOrNull("icon")
            if (icon == null || !IDENTIFIER.matches(icon) ||
                icon.toByteArray(Charsets.UTF_8).size > WireLimits.MAX_IDENTIFIER_OCTETS)
                throw ContentInvalid("$path.icon", "must be an identifier")
        }
    }
}
