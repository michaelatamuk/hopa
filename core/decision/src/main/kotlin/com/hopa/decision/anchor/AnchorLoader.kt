package com.hopa.decision.anchor

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject

/**
 * Reads `app.json`, `graph.json` and `rules.json` of one app. The files are
 * written for the Python prototype too, so Python's `(?P<name>...)` groups are
 * turned into Java's `(?<name>...)`.
 */
object AnchorLoader {
    private val json = Json { ignoreUnknownKeys = true }

    // Shared with Python, so group names must be Java-legal: Java named
    // groups only allow [A-Za-z][A-Za-z0-9]* (no underscores). Keep that in
    // mind when extending app.json mission patterns.
    private val group = Regex("""\(\?P?<([A-Za-z][A-Za-z0-9_]*)>""")

    fun load(appJson: String, graphJson: String, rulesJson: String): AnchorApp {
        val app = json.parseToJsonElement(appJson).jsonObject
        val graph = graph(json.parseToJsonElement(graphJson).jsonObject)
        val rules = json.parseToJsonElement(rulesJson).jsonObject.array("rules").map { rule(it.jsonObject) }
        return AnchorApp(
            name = app.string("name"),
            packageName = app.string("package"),
            homeState = app.string("home_state"),
            missions = app.array("missions").map { mission(it.jsonObject) },
            finishStates = app.array("finish_states").map { it.text() }.toSet(),
            outcomes = app.obj("outcomes").mapValues { it.value.text() },
            labelCues = app.obj("label_cues").mapValues { (_, v) -> v.jsonArray.map { it.text() } },
            graph = graph,
            rules = rules,
            collect = (app["collect"] as? JsonObject)?.let { listSpec(it) },
            dateVars = app.bool("date_vars"),
            homeVia = (app["home_via"] as? JsonObject)?.let { home ->
                HomeVia(
                    drawerState = home.string("drawer_state", ""),
                    drawerButton = selector(home["drawer_button"] as? JsonObject) ?: error(
                        "anchor data: missing home_via.drawer_button",
                    ),
                    homeRow = selector(home["home_row"] as? JsonObject) ?: error(
                        "anchor data: missing home_via.home_row",
                    ),
                    todayButton = selector(home["today_button"] as? JsonObject),
                    backStates = home.array("back_states").map { it.text() }.toSet(),
                )
            },
            stripPrefix = app.array("strip_app_prefix").map { it.text() },
            stripSuffix = app.array("strip_app_suffix").map { it.text() },
            kindTerminals = app.obj("kind_terminals").mapValues { (_, v) ->
                v.jsonArray.map { it.text() }.toSet()
            },
            requiresTyped = app.obj("requires_typed").mapValues { it.value.text() },
            requireFinalKinds = app.array("require_final_kinds").map { it.text() }.toSet(),
            modeTerminals = app.obj("mode_terminals").mapValues { (_, v) ->
                v.jsonArray.map { it.text() }.toSet()
            },
            modeTerminalKinds = app.array("mode_terminal_kinds").map { it.text() }.toSet()
                .ifEmpty { setOf("navigate") },
            modeCues = app.obj("mode_cues").mapValues { (_, v) -> v.jsonArray.map { it.text() } },
            timeWords = app.array("time_words").map { it.text() }.toSet(),
            maskVars = app.array("mask_vars").map { it.text() },
            dates = (app["dates"] as? JsonObject)?.let { DatesSpec(fields = it.array("fields").map { f -> f.text() }) },
            verifySend = (app["verify_send"] as? JsonObject)?.let { verify ->
                SendVerify(
                    query = verify.string("query"),
                    rowTextId = verify.string("row_text_id"),
                    rowText = verify.string("row_text"),
                    timeoutS = (verify["timeout_s"] as? JsonPrimitive)?.intOrNull ?: 30,
                    path = verify.array("path").map { it.text() }.ifEmpty { listOf("s1", "s10", "s11") },
                    results = verify.string("results", "s12"),
                    empty = verify.string("empty", "s14"),
                )
            },
        )
    }

    private fun listSpec(obj: JsonObject): ListSpec = ListSpec(
        states = obj.array("states").map { it.text() }.toSet(),
        key = obj.string("key", "subject"),
        fields = obj.obj("fields").mapValues { it.value.text() },
        max = (obj["max"] as? JsonPrimitive)?.intOrNull ?: 50,
        maxScrolls = (obj["max_scrolls"] as? JsonPrimitive)?.intOrNull ?: 10,
    )

    private fun mission(obj: JsonObject): MissionSpec {
        val raw = obj.string("pattern")
        return MissionSpec(
            kind = obj.string("kind", "mission"),
            pattern = Regex(raw.replace("(?P<", "(?<"), RegexOption.IGNORE_CASE),
            groups = group.findAll(raw).map { it.groupValues[1] }.toList(),
            uniqueWords = obj.array("unique_words").map { it.text() },
            fields = obj.obj("fields").mapValues { it.value.text() },
            choices = obj.obj("choices").mapValues { (_, v) ->
                (v as? JsonObject).orEmpty().mapKeys { it.key.lowercase() }.mapValues { it.value.text() }
            },
            fill = obj.obj("fill").mapValues { it.value.text() },
            engineTask = obj["engine_task"]?.text()?.takeIf { it.isNotBlank() },
            then = (obj["then"] as? JsonObject)?.let { link ->
                ChainSpec(app = link.string("app"), mission = link.string("mission"))
            },
        )
    }

    private fun graph(obj: JsonObject): AnchorGraph {
        val states = obj.array("states").map { element ->
            val s = element.jsonObject
            val identify = s["identify"] as? JsonObject ?: JsonObject(emptyMap())
            AnchorState(
                id = s.string("id"),
                label = s.string("label"),
                final = s.bool("final"),
                priority = identify["priority"]?.let { (it as? JsonPrimitive)?.intOrNull } ?: 0,
                conditions = identify.array("conditions").map { c -> condition(c.jsonObject) },
                transitions = s.array("transitions").map { t -> transition(t.jsonObject) },
            )
        }
        return AnchorGraph(states.associateBy { it.id })
    }

    private fun condition(obj: JsonObject): Condition {
        val value = obj["value"]
        val values = if (value is JsonArray) value.map { it.text() } else listOf(value?.text().orEmpty())
        return Condition(kind = obj.string("kind"), values = values, id = obj["id"]?.text())
    }

    private fun selector(obj: JsonObject?): Selector? = obj?.let {
        val valueElement = it["value"]
        val value = (valueElement as? JsonPrimitive)?.contentOrNull.orEmpty()
        val point = (valueElement as? JsonArray)?.takeIf { a -> a.size == 2 }?.let { a ->
            Pair((a[0] as? JsonPrimitive)?.intOrNull ?: 0, (a[1] as? JsonPrimitive)?.intOrNull ?: 0)
        }
        Selector(
            by = it.string("by"),
            value = value,
            match = it.string("match", "exact"),
            childIndex = (it["child_index"] as? JsonPrimitive)?.intOrNull,
            withinIds = it.array("within_ids").map { id -> id.text() },
            tapAncestor = it.string("tap", "") == "clickable_ancestor",
            widgetClass = it["class"]?.text(),
            ancestorText = it["ancestor_text"]?.text(),
            minY = (it["min_y"] as? JsonPrimitive)?.intOrNull,
            maxY = (it["max_y"] as? JsonPrimitive)?.intOrNull,
            point = point,
        )
    }

    private fun transition(obj: JsonObject): AnchorTransition {
        val find = obj["find"] as? JsonObject
        return AnchorTransition(
            to = obj.string("to"),
            op = obj.string("op"),
            target = obj.string("target", ""),
            find = selector(find),
            text = obj["text"]?.text(),
            key = obj["key"]?.text(),
            approval = obj.bool("approval"),
            outward = obj.bool("outward"),
            then = obj["then"]?.text(),
            move = (obj["move"] as? JsonObject)?.let { move(it) },
            waitMs = (obj["wait_ms"] as? JsonPrimitive)?.intOrNull ?: 0,
        )
    }

    private fun move(obj: JsonObject): Move {
        fun pair(key: String): Pair<Int?, Int?> {
            val list = (obj[key] as? JsonArray).orEmpty()
            val x = list.getOrNull(0)?.let { (it as? JsonPrimitive)?.intOrNull }
            val y = list.getOrNull(1)?.let { (it as? JsonPrimitive)?.intOrNull }
            return x to y
        }
        val from = pair("from")
        val to = pair("to")
        val delta = pair("delta")
        return Move(
            fromX = from.first,
            fromY = from.second,
            toX = to.first,
            toY = to.second,
            deltaX = delta.first ?: 0,
            deltaY = delta.second ?: 0,
            durationMs = (obj["duration_ms"] as? JsonPrimitive)?.intOrNull ?: 0,
        )
    }

    private fun rule(obj: JsonObject): AnchorRule {
        val intent = obj["intent_value"]
        return AnchorRule(
            id = obj.string("id", ""),
            decision = obj.string("decision"),
            intentKind = obj.string("intent_kind"),
            intentValues = if (intent is JsonArray) intent.map { it.text() } else listOf(intent?.text().orEmpty()),
            progressKind = obj.string("progress_kind"),
            progressValue = obj["progress_value"]?.let { (it as? JsonPrimitive)?.contentOrNull },
            probability = (obj["probability"] as? JsonPrimitive)?.doubleOrNull ?: 0.0,
            description = obj.string("description", ""),
            intentNone = obj.array("intent_none").map { it.text() },
            intentNoneBy = obj.array("intent_none_by").map { it.text() },
        )
    }

    private fun JsonElement.text(): String = (this as? JsonPrimitive)?.contentOrNull.orEmpty()

    private fun JsonObject.string(key: String, default: String? = null): String =
        this[key]?.text() ?: default ?: error("anchor data: missing '$key'")

    private fun JsonObject.bool(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull ?: false

    private fun JsonObject.array(key: String): List<JsonElement> = (this[key] as? JsonArray).orEmpty()

    private fun JsonObject.obj(key: String): Map<String, JsonElement> = (this[key] as? JsonObject).orEmpty()
}
