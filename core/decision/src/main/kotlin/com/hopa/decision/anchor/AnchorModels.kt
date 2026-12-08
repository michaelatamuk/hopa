package com.hopa.decision.anchor

/**
 * Decision-anchor data for one app, loaded from `spec/anchors/<app>/`
 * (ADR-0027). The Python prototype in `anchor/` reads the same files.
 */
data class AnchorApp(
    val name: String,
    val packageName: String,
    val homeState: String,
    val missions: List<MissionSpec>,
    val finishStates: Set<String>,
    val outcomes: Map<String, String>,
    val labelCues: Map<String, List<String>>,
    val graph: AnchorGraph,
    val rules: List<AnchorRule>,
    /** How to read the mail list on the states that end with one; null when the app has none. */
    val collect: ListSpec? = null,
    /**
     * The app's selectors are relative to the device date (the calendar): the
     * policy fills the graph's `${...}` templates from the device date before
     * identifying a screen.
     */
    val dateVars: Boolean = false,
    /**
     * How to get the app back to its home state before the mission runs (the
     * calendar may open on whatever view the person left it on); null when the
     * app has no such path.
     */
    val homeVia: HomeVia? = null,
    /**
     * Launch-clause prefixes stripped before mission matching: "open agoda and",
     * "launch the agoda app to". Longest first, so a "... and" clause strips
     * before the bare "open agoda". Same semantics as `strip_app_prefix` in
     * `anchor/anchor_replay.py`.
     */
    val stripPrefix: List<String> = emptyList(),
    /**
     * App-name suffixes stripped before mission matching ("... on Agoda"), the
     * same way `strip_app_suffix` works in the Python prototype.
     */
    val stripSuffix: List<String> = emptyList(),
    /**
     * Mission kinds -> their terminal states: a kind only finishes on its own
     * screens (the calendar's "next week" mission never finishes on the day
     * view; Agoda's `list_hotels` finishes only on s5). Same semantics as
     * `kind_terminals` in `anchor/anchor_replay.py`.
     */
    val kindTerminals: Map<String, Set<String>> = emptyMap(),
    /**
     * Mission kind -> a state that must appear in the call history before a
     * finish is accepted (maps `navigate`: s8, the destination was actually
     * typed). A route restored from the app's memory never qualifies.
     */
    val requiresTyped: Map<String, String> = emptyMap(),
    /** Mission kinds that must end on a graph-final state (maps `search`). */
    val requireFinalKinds: Set<String> = emptySet(),
    /** Derived travel mode -> the route terminals that accept a finish (maps). */
    val modeTerminals: Map<String, Set<String>> = emptyMap(),
    /** The mission kinds the mode terminals gate applies to. */
    val modeTerminalKinds: Set<String> = setOf("navigate"),
    /** Cue word -> travel mode (maps); absent when the app has no modes. */
    val modeCues: Map<String, List<String>> = emptyMap(),
    /** Words that make an 'on <word>' clause a time constraint, not a method (maps). */
    val timeWords: Set<String> = emptySet(),
    /** Variable names whose values are masked in the engine task (maps: src, dst). */
    val maskVars: List<String> = emptyList(),
    /**
     * Date templating for missions that carry dates (Agoda): the graph's
     * `${startday}`, `${startmonthyear}` etc. are filled from the parsed
     * mission dates, same as `mission_dates` in the Python prototype.
     */
    val dates: DatesSpec? = null,
    /** How an outward Send is proven afterwards (Gmail): search Sent, compare rows. */
    val verifySend: SendVerify? = null,
)

/**
 * The calendar's reset path: every content view has the drawer button; the
 * drawer has a home row; the home row keeps the last-viewed month, so "Jump to
 * Today" pins it to the device's current month afterwards. Same semantics as
 * `home_via` / `go_home_via` in `anchor/anchor_replay.py`.
 */
data class HomeVia(
    val drawerState: String,
    val drawerButton: Selector,
    val homeRow: Selector,
    val todayButton: Selector?,
    val backStates: Set<String>,
)

/** A list to read at the end (Gmail's inbox, a folder, search results): one row per item. */
data class ListSpec(
    val states: Set<String>,
    /** The field whose node marks a row (its nearest clickable ancestor is the row). */
    val key: String,
    /** Field name -> resource id suffix, in reading order. */
    val fields: Map<String, String>,
    val max: Int = 50,
    val maxScrolls: Int = 10,
)

/** One prompt shape: a pattern with named groups, and how each field is checked. */
data class MissionSpec(
    val kind: String,
    val pattern: Regex,
    val groups: List<String>,
    val uniqueWords: List<String>,
    val fields: Map<String, String>,
    /** For a "choice" field: what the prompt may say -> the name the app shows. */
    val choices: Map<String, Map<String, String>> = emptyMap(),
    /** Copy one captured field into others after matching (a search query fills src and dst). */
    val fill: Map<String, String> = emptyMap(),
    /** The task template the rules see verbatim; when absent the policy masks the mission. */
    val engineTask: String? = null,
    /**
     * The second app a mission hands off to when its own leg finishes (maps
     * navigate -> calendar add event). One prompt, two apps; the mission
     * template is filled from the first leg's variables before it is parsed
     * with the second app's own patterns.
     */
    val then: ChainSpec? = null,
)

/** The next mission of a chained prompt: an app name and the mission template. */
data class ChainSpec(
    /** The [AnchorApp.name] of the second app ("calendar"). */
    val app: String,
    /** A mission in that app's own patterns, with `${var}` values from the first leg. */
    val mission: String,
)

data class AnchorRule(
    val id: String,
    val decision: String,
    val intentKind: String,
    val intentValues: List<String>,
    val progressKind: String,
    val progressValue: String?,
    val probability: Double,
    val description: String,
    /** Words that must be absent from the task and question for the intent to match. */
    val intentNone: List<String> = emptyList(),
    /**
     * VALID method words for a 'by <word>' / 'on <word>' clause in the task.
     * When set, a clause whose method word is NOT in this list cancels the
     * intent -- so ANY non-valid method (not just an enumerated one) is
     * treated as a mode mention instead of "no mode mentioned".
     */
    val intentNoneBy: List<String> = emptyList(),
)

data class AnchorGraph(val states: Map<String, AnchorState>)

data class AnchorState(
    val id: String,
    val label: String,
    val final: Boolean,
    val priority: Int,
    val conditions: List<Condition>,
    val transitions: List<AnchorTransition>,
)

/** A landmark: all of a state's conditions must hold on the screen. */
data class Condition(
    val kind: String,
    val values: List<String>,
    /** Ties a text condition to one field, so the same words elsewhere do not count. */
    val id: String? = null,
)

data class AnchorTransition(
    val to: String,
    val op: String,
    val target: String,
    val find: Selector?,
    val text: String?,
    val key: String?,
    /** A destructive action (delete): never executed without a person's yes. */
    val approval: Boolean,
    /** An outward action (Send): runs only after a person's yes, and is proven afterwards. */
    val outward: Boolean = false,
    /**
     * When set, this action finishes the goal: the loop executes it and ends the
     * turn with this answer (a graph's last edge). The save of a created event
     * uses it, because the screen the app lands on afterwards is not reliable.
     */
    val then: String? = null,
    /** A drag/swipe: pinned or delta endpoints (the calendar's slow drags, maps swipes). */
    val move: Move? = null,
    /** Extra settling budget for lazily-rendered screens (Agoda webviews), in ms. */
    val waitMs: Int = 0,
)

data class Selector(
    val by: String,
    val value: String,
    val match: String = "exact",
    val childIndex: Int? = null,
    val withinIds: List<String> = emptyList(),
    val tapAncestor: Boolean = false,
    /** Only nodes of exactly this widget class (the graph's "class" filter). */
    val widgetClass: String? = null,
    /** The node must sit under an ancestor with this (filled) text. */
    val ancestorText: String? = null,
    /** Only nodes whose top edge is at or below this y. */
    val minY: Int? = null,
    /** Only nodes whose top edge is above this y. */
    val maxY: Int? = null,
    /** A fixed tap point for controls the tree cannot see at all (Agoda's WebView field). */
    val point: Pair<Int, Int>? = null,
)

data class AnchorPrediction(
    val chosen: String?,
    val confidence: Double,
    val askModel: Boolean,
    val matched: List<AnchorRule>,
)

/** OK: act on it. NEEDS_USER: ask the person. NEEDS_MODEL: no pattern covers it. */
data class ParsedMission(
    val status: String,
    val kind: String? = null,
    val variables: Map<String, String> = emptyMap(),
    val reason: String = "",
    /** The matched pattern, so the policy can read its engine_task template. */
    val spec: MissionSpec? = null,
)
