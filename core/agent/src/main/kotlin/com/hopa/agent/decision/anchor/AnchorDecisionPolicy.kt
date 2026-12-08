package com.hopa.agent.decision.anchor

import com.hopa.agent.decision.Decision
import com.hopa.agent.decision.DecisionInput
import com.hopa.agent.decision.DecisionOutcome
import com.hopa.agent.decision.DecisionPolicy
import com.hopa.contracts.wire.Action
import com.hopa.decision.anchor.AnchorApp
import com.hopa.decision.anchor.AnchorDates
import com.hopa.decision.anchor.AnchorEngine
import com.hopa.decision.anchor.AnchorState
import com.hopa.decision.anchor.AnchorTransition
import com.hopa.decision.anchor.ChainSpec
import com.hopa.decision.anchor.FlatNode
import com.hopa.decision.anchor.ListSpec
import com.hopa.decision.anchor.MissionParser
import com.hopa.decision.anchor.ParsedMission
import com.hopa.decision.anchor.ScreenMatcher
import com.hopa.decision.anchor.Selector
import java.time.LocalDate

/**
 * The decision anchors in the graph slot of the ladder (ADR-0027): the
 * "Graph for this app" path of docs/design/architecture/turn-flow.md, next to
 * the hand-written graph and under the same name, so the receipt and the chat
 * say "Anchors". It answers the
 * steps it is sure of and says [Decision.NoPath] for the rest, so the next rung
 * (a command, the model) takes that step. That is the escalation order
 * anchor -> model -> person: the anchors never ask the person about an
 * ambiguity, only the model does.
 *
 * - The prompt is read once ([MissionParser]); an unknown, invalid or ambiguous
 *   prompt is NoPath for the whole turn.
 * - Each step identifies the screen, lets the rules pick the next state, and
 *   turns that transition into `ui.tap` / `ui.type` / `ui.back` / `ui.launch`
 *   / `ui.swipe`. Several transitions to one state are alternatives, tried in
 *   order.
 * - An `approval` transition (a delete) and an `outward` one (Gmail Send) are
 *   never tapped silently: the policy asks the person ([Decision.Ask]) and the
 *   person's answer resumes the exact reviewed step through [AnchorApprovalStore]
 *   - once, and only while the reviewed screen is still on screen. A Send is
 *   proven afterwards: the matching rows in Sent must have changed between a
 *   snapshot before composing and one after sending.
 * - A list at the end (inbox, folder, search results) is read whole, scrolling
 *   until no new row shows.
 * - Unknown screen, abstaining rules, a control that is not on screen, or a key
 *   HOPA cannot press (Enter): NoPath.
 *
 * One instance serves one turn: [goal] is the turn's goal. [now] is the device
 * date (the calendar's "today"): its selectors are relative to it.
 */
class AnchorDecisionPolicy(
    private val goal: String,
    private val apps: List<AnchorApp>,
    private val threshold: Double = AnchorEngine.DEFAULT_THRESHOLD,
    private val now: LocalDate = LocalDate.now(),
    private val approvals: AnchorApprovalStore? = null,
) : DecisionPolicy {
    /** The graph slot's name: the receipt turns it into TurnSource.GRAPH ("Anchors"). */
    override val name: String = "anchors"

    private var started = false
    private var app: AnchorApp? = null
    private var kind: String = ""
    private val variables = LinkedHashMap<String, String>()
    private val calls = ArrayList<String>()
    private var current: String? = null
    private var launched = false

    /** The task the rules see: masked and canonicalized (same as engine_task in Python). */
    private var task: String = ""

    /** The derived travel mode for apps with mode cues (maps); null elsewhere. */
    private var mode: String? = null

    /** The home prelude (home_via): the mission starts only from the home state. */
    private var homeReached = false
    private var afterHomeRow = false

    /** The approval this turn resumes, when the goal answers a pending question. */
    private var pending: AnchorApproval? = null

    /**
     * The second mission this prompt hands off to (app.json `"then"`), and
     * whether it already started: one turn, two apps, the second leg parsed
     * and driven exactly like a one-app mission.
     */
    private var chain: ChainSpec? = null
    private var chainStarted = false

    /** The first leg ended on a step whose `then` would have finished the turn. */
    private var chainPending = false

    /**
     * One re-observation after an act whose expected state did not show yet:
     * the executor's after-observation can catch a screen mid-transition (a
     * closing drawer, a save that is still animating), and re-tapping a control
     * while it moves is how runs lose their place. An `ui.observe` costs one
     * step and hands back the settled screen. A transition's `wait_ms` extends
     * the budget for lazily-rendered screens (Agoda webviews).
     */
    private var settle = false
    private var settleRounds = 0
    private var settleBudget = 0

    /** The list read so far at the end, across scrolls. */
    private val listed = ArrayList<Map<String, String>>()
    private val listedKeys = HashSet<List<String>>()
    private var listPages = 0

    /** Why the last step was handed on, for the run log and tests. */
    var lastReason: String = ""
        private set

    override suspend fun decide(input: DecisionInput): DecisionOutcome {
        if (!started) {
            started = true
            choose()
        }
        // The first leg of a chained prompt finished on the last step (a save
        // whose `then` would have ended the turn): switch apps before reading
        // the next screen.
        if (chainPending) return startChain()
        val chosen = app ?: return pass(lastReason.ifBlank { "no anchor mission" })
        if (input.atStepLimit) {
            // The loop's last look: when the final state is already on screen
            // (the last act landed just before the limit), finish the turn
            // instead of handing a done turn to the model.
            val last = input.observation
            if (last != null && last.app.equals(chosen.packageName, ignoreCase = true)) {
                val nodes = ScreenMatcher.flatten(last.tree)
                val actual = ScreenMatcher.identify(chosen.graph, nodes, variables)
                val state = actual?.let { chosen.graph.states[it] }
                if (state != null && state.final && finishAccepted(chosen, state)) {
                    return finished(chosen, state, nodes)
                }
            }
            return pass("step limit: the model sums up")
        }
        val observation = input.observation ?: return pass("no screen")
        if (observation.app.isNotEmpty() && !observation.app.equals(chosen.packageName, ignoreCase = true)) {
            if (launched) return pass("${chosen.packageName} is not in front")
            launched = true
            return act(Action(kind = "ui.launch", app = chosen.packageName, timeoutMs = 8_000))
        }
        val nodes = ScreenMatcher.flatten(observation.tree)
        // resolve_actual: the tracked state wins while its landmarks hold (some
        // live screens are indistinguishable), UNLESS a strictly
        // HIGHER-priority state's landmarks also hold - then the more specific
        // state wins. Same semantics as resolve_actual in the Python prototype.
        val tracked = current?.let { chosen.graph.states[it] }
        val actual: String? = if (tracked != null && tracked.conditions.isNotEmpty() &&
            ScreenMatcher.holds(tracked.conditions, nodes, variables)
        ) {
            val found = ScreenMatcher.identify(chosen.graph, nodes, variables)
            if (found != null && found != tracked.id &&
                (chosen.graph.states[found]?.priority ?: 0) > tracked.priority
            ) {
                found
            } else {
                tracked.id
            }
        } else {
            ScreenMatcher.identify(chosen.graph, nodes, variables)
        }
        // The screen did not reach the state the last act expected: look again
        // instead of re-tapping a control that is still moving, up to the
        // transition's settling budget.
        if (settle) {
            if (actual != current) {
                if (settleRounds < settleBudget) {
                    settleRounds++
                    return act(Action(kind = "ui.observe"))
                }
            }
            settle = false
        }
        // The person answered a pending question: the reviewed screen must
        // still be on screen, and the approved step runs exactly once. take()
        // is atomic, so of two concurrent answers only one runs the step; the
        // other treats null as "already answered".
        val approval = pending
        if (approval != null) {
            pending = null
            val taken = approvals?.take(goal)
            if (taken == null) {
                return pass("the question was already answered elsewhere")
            }
            if (goal.trim() == taken.no) {
                return pass("the person said no")
            }
            if (actual != taken.state) {
                return pass("the screen changed since the question (now ${actual ?: "unknown"}); nothing was done")
            }
            val tr = taken.transition
            val action = transition(tr, nodes) ?: return pass("the approved control is not on screen; nothing was done")
            if (tr.outward) {
                proofBefore = taken.sentBefore
                sentPhase = AFTER
                sentStep = SEARCH
                sentBacks = 0
            }
            return act(action, tr.then)
        }
        // The Sent snapshot for a send mission: read the matching rows before
        // composing, and again after the send, to prove it.
        if (sentPhase != NONE) {
            sentSnapshot(chosen, actual, nodes)?.let { return it }
        }
        if (actual == null) {
            // The home row keeps the last-viewed month, so the grid after it can
            // show a month no state matches: Jump to Today pins the current one.
            val via = chosen.homeVia
            val todayButton = via?.todayButton
            if (!homeReached && todayButton != null && afterHomeRow) {
                val today = tapAction(todayButton, nodes)
                if (today != null) {
                    afterHomeRow = false
                    current = null
                    settleOnce()
                    return act(today)
                }
            }
            // Any other unknown screen before the mission still has the drawer
            // button (a schedule of another month, a settings sub-page): the
            // drawer is the way home.
            if (!homeReached && via != null) {
                val drawer = tapAction(via.drawerButton, nodes)
                if (drawer != null) {
                    current = null
                    settleOnce()
                    return act(drawer)
                }
            }
            return pass("unknown screen")
        }
        if (actual != current) {
            current = actual
            calls += actual
        }
        // The goal state may already be on screen (the event exists): finish
        // before the home prelude would drag the app away from it. Only a
        // graph-final state may finish this way; a plain finish state (Gmail's
        // inbox) still needs the engine's FINISH prediction, or a send would
        // end before it starts.
        val state = chosen.graph.states.getValue(actual)
        if (state.final && finishAccepted(chosen, state)) return finished(chosen, state, nodes)
        // The calendar may open on whatever view the person left it on: drive it
        // to its home state first, the same way the Python replay's home_via does.
        if (!homeReached && chosen.homeVia != null && actual != chosen.homeState) {
            return homeStep(chosen, actual, nodes)
        }
        homeReached = true
        val options = state.transitions.map { it.to }.toSet() + AnchorEngine.FINISH
        val prediction = AnchorEngine.predict(chosen.rules, task, calls, options, threshold, kind = kind)
        if (prediction.askModel) return pass("rules abstain at $actual")
        val next = prediction.chosen!!
        if (next == AnchorEngine.FINISH) {
            return if (finishAccepted(chosen, state)) finished(chosen, state, nodes) else pass("finish at $actual")
        }
        // Several transitions may lead to the chosen state (tap the suggestion,
        // else press Enter): the first one HOPA can do on this screen wins.
        lastReason = ""
        for (tr in state.transitions.filter { it.to == next }) {
            if (tr.approval || tr.outward) return ask(chosen, state, tr)
            val action = transition(tr, nodes)
            if (action != null) {
                if (tr.then != null && chain != null && !chainStarted) {
                    // The leg is done, but the prompt goes on in another app:
                    // drop the leg's answer and continue on the next decision.
                    chainPending = true
                    return act(action)
                }
                return act(action, tr.then)
            }
            if (lastReason.isNotEmpty()) break
        }
        return pass(lastReason.ifBlank { "cannot reach $next from $actual on this screen" })
    }

    private fun choose() {
        // The person's answer to a pending question resumes the reviewed step;
        // "Yes"/"No" matches no mission pattern, so the store is checked first.
        val resumed = approvals?.peek(goal)
        if (resumed != null) {
            val target = apps.firstOrNull { it.name == resumed.appName }
            if (target == null) {
                lastReason = "the approved app is not available"
                return
            }
            app = target
            kind = resumed.kind
            task = maskTask(target, resumed.mission)
            variables.putAll(resumed.variables)
            current = resumed.state
            calls += resumed.state
            homeReached = true
            pending = resumed
            return
        }
        for (candidate in apps) {
            val parsed = MissionParser.parse(candidate, goal)
            when (parsed.status) {
                "OK" -> {
                    if (!adopt(candidate, parsed, goal)) return
                    return
                }
                // anchor -> model -> person: an ambiguous prompt goes to the model
                "NEEDS_USER" -> {
                    lastReason = "ambiguous prompt: ${parsed.reason}"
                    return
                }
            }
        }
    }

    /**
     * Take a parsed mission as this policy's leg: its app, kind, variables and
     * task, plus the app-specific preparation (device dates, the Sent snapshot
     * before a send). Returns false when the leg cannot run, with [lastReason]
     * saying why; the caller then hands the turn to the next rung.
     */
    private fun adopt(candidate: AnchorApp, parsed: ParsedMission, mission: String): Boolean {
        app = candidate
        kind = parsed.kind.orEmpty()
        chain = parsed.spec?.then
        variables.putAll(parsed.variables)
        variables["to"]?.takeIf { MissionParser.EMAIL.matches(it) }?.let { variables["to_address"] = it }
        if (candidate.dateVars) {
            // The calendar's selectors are relative to the device date:
            // fill the ${...} templates the graph's identify/selectors
            // reference (same as date_context in the Python prototype).
            AnchorDates.context(now).forEach { (key, value) -> variables.putIfAbsent(key, value) }
            // The date text field wants zero-padded MM/DD/YYYY.
            variables["date"]?.let { raw ->
                AnchorDates.dateInput(raw)?.let { variables["date_input"] = it }
            }
        }
        val dateSpec = candidate.dates
        if (dateSpec != null) {
            // The mission carries the dates itself (Agoda): derive the
            // templating tokens and refuse impossible ranges. A problem
            // hands the whole turn to the model.
            val problems = AnchorDates.missionDates(dateSpec, variables, now)
            if (problems.isNotEmpty()) {
                app = null
                lastReason = "unusable dates: ${problems.joinToString("; ")}"
                return false
            }
        }
        mode = deriveMode(candidate, mission, variables)
        task = parsed.spec?.engineTask?.let { ScreenMatcher.fill(it, variables) }
            ?: maskTask(candidate, mission)
        // A mission that actually sends ("send ...") snapshots the matching
        // rows in Sent before composing, so the send can be proven afterwards.
        // A write-only mission ("write ...") sends nothing, so it needs no
        // snapshot and its draft is the answer.
        if (kind == SEND_KIND && candidate.verifySend != null && "send" in AnchorEngine.words(mission)) {
            val verify = candidate.verifySend!!
            variables["query"] = ScreenMatcher.fill(verify.query, variables)
            sentPhase = BEFORE
            sentStep = SEARCH
            sentBacks = 0
        }
        // An app without a home_via path starts its mission wherever it opens.
        homeReached = candidate.homeVia == null
        return true
    }

    /**
     * The first leg finished and the prompt names a second mission (a
     * `"then"` in the app.json mission): reset the leg's screen state, parse
     * the templated mission with the second app's own patterns, and launch
     * that app. The turn still ends by the second leg's own terminal or
     * answer, so nothing new executes silently.
     */
    private fun startChain(): DecisionOutcome {
        chainPending = false
        val link = chain
        chainStarted = true
        chain = null
        if (link == null) return pass("no chained mission")
        val target = apps.firstOrNull { it.name == link.app }
            ?: return pass("the chained app ${link.app} is not available")
        val mission = ScreenMatcher.fill(link.mission, variables)
        val parsed = MissionParser.parse(target, mission)
        if (parsed.status != "OK") {
            return pass("the chained mission is not understood: ${parsed.reason.ifBlank { parsed.status }}")
        }
        // A new leg: none of the first app's screens, calls or proof carry over.
        variables.clear()
        current = null
        calls.clear()
        listed.clear()
        listedKeys.clear()
        listPages = 0
        homeReached = false
        afterHomeRow = false
        settle = false
        settleRounds = 0
        settleBudget = 0
        sentPhase = NONE
        sentStep = SEARCH
        sentBacks = 0
        snapshotRows = emptyList()
        sentBefore = null
        proofBefore = null
        if (!adopt(target, parsed, mission)) {
            return pass(lastReason.ifBlank { "the chained mission is not usable" })
        }
        // The call history starts on the new app: its rules never see the
        // first app's states. The launch is explicit, so the next decision
        // reads the second app's home screen.
        launched = true
        return act(Action(kind = "ui.launch", app = target.packageName, timeoutMs = 8_000))
    }

    /**
     * The travel mode the rules' mode terminals check against, app-driven
     * (maps): "car"/"walk"/"transit"/"bicycle"/"default"/"unsupported", or null
     * for apps without mode cues. The explicit 'by <method>' clause wins over
     * cue words, whose address values are masked first; an 'on <day/time>'
     * clause is a time constraint, not a method. Same semantics as
     * `derive_mode` in `anchor/anchor_replay.py`.
     */
    private fun deriveMode(chosen: AnchorApp, mission: String, vars: MutableMap<String, String>): String? {
        val cues = chosen.modeCues
        if (cues.isEmpty()) return null
        fun scan(tokens: Set<String>): String? {
            for ((modeName, words) in cues) if (words.any { it in tokens }) return modeName
            return null
        }
        val byWord = vars["bymode"]
        if (!byWord.isNullOrBlank()) return scan(AnchorEngine.words(byWord).toSet()) ?: "unsupported"
        val onWord = vars["onword"]
        if (!onWord.isNullOrBlank()) {
            if (AnchorEngine.words(onWord).all { it in chosen.timeWords }) {
                vars["time"] = onWord // a time constraint, not a method
                return "default"
            }
            return scan(AnchorEngine.words(onWord).toSet()) ?: "unsupported"
        }
        return scan(AnchorEngine.words(maskTask(chosen, mission)).toSet()) ?: "default"
    }

    /**
     * The task string the rules see when a mission declares no `engine_task`:
     * the values of the named variables are replaced by their placeholders
     * (longest first) so street or place names cannot leak into intent or mode
     * matching, and an 'on <day/time>' clause is rewritten as 'at <time>' so
     * the rules' by_/on_ method check does not treat it as a travel method.
     * Same semantics as `mask_variables` / `engine_task` in the Python
     * prototype.
     */
    private fun maskTask(chosen: AnchorApp, mission: String): String {
        var text = mission
        chosen.maskVars
            .mapNotNull { name -> variables[name]?.takeIf { it.isNotBlank() && "{" !in it }?.let { name to it } }
            .sortedByDescending { it.second.length }
            .forEach { (name, value) -> text = text.replace(value, "\${$name}") }
        val onWord = variables["onword"]
        if (onWord != null && chosen.timeWords.isNotEmpty() &&
            AnchorEngine.words(onWord).all { it in chosen.timeWords }
        ) {
            text = Regex("\\bon\\s+" + Regex.escape(onWord) + "\\b", RegexOption.IGNORE_CASE)
                .replaceFirst(text, "at $onWord")
        }
        return text
    }

    /**
     * A finish is only accepted when the mission's data actually made it onto
     * the screen, the same as `finish_accepted` in the Python prototype, in
     * the same order: a `requires_typed` state must appear in the call history
     * first (Agoda's sorted list must have visited the sort sheet), then a
     * `require_final_kinds` mission must end on a graph-final state, then apps
     * with kind terminals only finish on their own kind's screens (or on a
     * graph-final state for kinds the app never declared), then a navigation
     * mission must end on a terminal of its own derived mode.
     */
    private fun finishAccepted(chosen: AnchorApp, state: AnchorState): Boolean {
        val required = chosen.requiresTyped[kind]
        if (required != null && required !in calls) return false
        if (kind in chosen.requireFinalKinds && !state.final) return false
        val kindTerminals = chosen.kindTerminals
        if (kindTerminals.isNotEmpty()) {
            // A kind with declared terminals only finishes on them; a kind the
            // app never declared (the calendar's add_event, whose save carries
            // `then`) may still finish on a graph-final state - a8, "event
            // saved" - but a declared empty list (Agoda's book_hotel) never
            // does: the anchors must not claim a booking they did not make.
            return state.id in kindTerminals[kind].orEmpty() || (state.final && kind !in kindTerminals)
        }
        val modeTerminals = chosen.modeTerminals
        if (modeTerminals.isNotEmpty() && kind in chosen.modeTerminalKinds) {
            return state.id in modeTerminals[mode ?: "default"].orEmpty()
        }
        return state.id in chosen.finishStates || state.final
    }

    /**
     * One step of the home prelude (home_via): back out of search/settings/event
     * screens, use the drawer's home row from the drawer, and open the drawer
     * from every other known content view. Same semantics as `go_home_via` in
     * `anchor/anchor_replay.py`, minus the hard reset (a step it cannot take is
     * handed to the model instead).
     */
    private fun homeStep(chosen: AnchorApp, actual: String?, nodes: List<FlatNode>): DecisionOutcome {
        val via = chosen.homeVia ?: return pass("no home path")
        if (actual != null && actual in via.backStates) {
            current = null
            settleOnce()
            return act(Action(kind = "ui.back"))
        }
        if (actual == via.drawerState) {
            current = null
            val row = tapAction(via.homeRow, nodes)
            if (row != null) {
                afterHomeRow = true
                settleOnce()
                return act(row)
            }
            return pass("the home row is not on screen")
        }
        current = null
        val drawer = tapAction(via.drawerButton, nodes)
            ?: return pass(lastReason.ifBlank { "the drawer button is not on screen" })
        settleOnce()
        return act(drawer)
    }

    /**
     * One step of the Sent snapshot drive, or null when the phase finished on
     * this screen and the normal flow may continue. Before composing: inbox ->
     * search -> query -> results, read the matching rows, back to the inbox.
     * After the send: the same drive, then the rows are compared with the
     * pre-send fingerprint and the turn answers. Same semantics as
     * `search_snapshot` / `send_proven` in `anchor/anchor_replay.py`.
     */
    private fun sentSnapshot(chosen: AnchorApp, actual: String?, nodes: List<FlatNode>): DecisionOutcome? {
        val verify = chosen.verifySend ?: return pass("no send proof declared")
        return when (sentStep) {
            SEARCH -> {
                if (actual == null) return pass("unknown screen")
                if (actual != verify.path.first()) {
                    return pass("the Sent snapshot starts from ${verify.path.first()}, not $actual")
                }
                sentStep = TYPE
                moveTo(chosen, actual, verify.path[1], nodes)
            }
            TYPE -> {
                if (actual != verify.path[1]) {
                    return pass("the Sent snapshot lost its place (on ${actual ?: "unknown"})")
                }
                sentStep = SUBMIT
                moveTo(chosen, actual!!, verify.path[2], nodes)
            }
            SUBMIT -> {
                if (actual != verify.path[2]) {
                    return pass("the Sent snapshot lost its place (on ${actual ?: "unknown"})")
                }
                sentStep = READ
                moveTo(chosen, actual!!, verify.results, nodes)
            }
            READ -> {
                if (actual == verify.results || actual == verify.empty) {
                    snapshotRows = ScreenMatcher.sentRows(
                        nodes,
                        verify.rowTextId,
                        ScreenMatcher.fill(verify.rowText, variables),
                    )
                    sentStep = BACK
                    sentBacks = 0
                    return act(Action(kind = "ui.back"))
                }
                // results can take a moment to load: look again
                return act(Action(kind = "ui.observe"))
            }
            else -> {
                if (actual == verify.path.first()) {
                    val rows = snapshotRows
                    snapshotRows = emptyList()
                    val after = sentPhase == AFTER
                    sentPhase = NONE
                    if (after) {
                        val before = proofBefore
                        val proven = before != null && rows.isNotEmpty() && rows != before
                        return DecisionOutcome(
                            Decision.Say(
                                if (proven) {
                                    "Sent, and the mail is in Sent."
                                } else {
                                    "I tapped Send, but Sent does not show the mail yet; " +
                                        "check the Outbox before trying again (nothing will be re-sent)."
                                },
                            ),
                            policy = name,
                        )
                    }
                    sentBefore = rows
                    // the snapshot is done: the mission flow continues on this screen
                    return null
                }
                if (sentBacks >= SNAPSHOT_BACKS) {
                    return pass("could not return to the inbox after the Sent snapshot")
                }
                sentBacks++
                current = null
                return act(Action(kind = "ui.back"))
            }
        }
    }

    /** The first transition from -> to, executed like any graph step. */
    private fun moveTo(chosen: AnchorApp, from: String, to: String, nodes: List<FlatNode>): DecisionOutcome {
        val state = chosen.graph.states.getValue(from)
        val tr = state.transitions.firstOrNull { it.to == to }
            ?: return pass("no $from -> $to transition for the Sent snapshot")
        // transition() already records the expected state via expect(): the
        // snapshot keeps one bookkeeping path.
        transition(tr, nodes)?.let { return act(it) }
        return pass(lastReason.ifBlank { "cannot take the $from -> $to step on this screen" })
    }

    /** The tap for a selector, without the graph bookkeeping [transition] does. */
    private fun tapAction(selector: Selector, nodes: List<FlatNode>): Action? {
        lastReason = ""
        val hit = ScreenMatcher.resolve(selector, nodes, variables).first ?: return null
        if (selector.point != null) {
            return Action(kind = "ui.tap", x = selector.point!!.first, y = selector.point!!.second)
        }
        val target = ScreenMatcher.tapTarget(hit, nodes, selector.tapAncestor)
        if (target.node.ref.isBlank()) return null
        return Action(kind = "ui.tap", ref = target.node.ref)
    }

    private fun transition(tr: AnchorTransition, nodes: List<FlatNode>): Action? {
        return when (tr.op) {
            "click" -> {
                val find = tr.find ?: return null
                if (find.point != null) {
                    // a fixed tap point for a control the tree cannot see
                    expect(tr)
                    Action(kind = "ui.tap", x = find.point!!.first, y = find.point!!.second)
                } else if (find.by == "recipient") {
                    val wanted = ScreenMatcher.fill(find.value, variables)
                    val (row, address, error) = ScreenMatcher.resolveRecipient(nodes, wanted)
                    if (row == null) {
                        lastReason = "recipient: $error"
                        return null
                    }
                    variables["to_address"] = address!!
                    val target = ScreenMatcher.tapTarget(row, nodes, find.tapAncestor || find.by == "recipient")
                    if (target.node.ref.isBlank()) return null
                    expect(tr)
                    Action(kind = "ui.tap", ref = target.node.ref)
                } else {
                    val hit = ScreenMatcher.resolve(find, nodes, variables).first ?: return null
                    val target = ScreenMatcher.tapTarget(hit, nodes, find.tapAncestor)
                    if (target.node.ref.isBlank()) return null
                    expect(tr)
                    Action(kind = "ui.tap", ref = target.node.ref)
                }
            }
            "set_text" -> {
                val focused = nodes.firstOrNull { it.node.focused && it.node.type.endsWith("EditText") }
                expect(tr)
                Action(
                    kind = "ui.type",
                    text = ScreenMatcher.fill(tr.text.orEmpty(), variables),
                    ref = focused?.node?.ref?.takeIf { it.isNotBlank() },
                )
            }
            "press" -> if (tr.key == "BACK") {
                expect(tr)
                Action(kind = "ui.back")
            } else {
                null // HOPA has no Enter action yet: the next rung submits this step
            }
            "swipe", "drag" -> {
                val move = tr.move ?: return null
                val (x, y, toX, toY) = when {
                    move.fromX != null && move.fromY != null && move.toX != null && move.toY != null ->
                        listOf(move.fromX, move.fromY, move.toX, move.toY)
                    else -> {
                        // a delta from the resolved node's center, or the screen center
                        val hit = tr.find?.let { ScreenMatcher.resolve(it, nodes, variables).first }
                        val bounds = hit?.node?.bounds
                        val cx = bounds?.let { (it[0] + it[2]) / 2 } ?: SCREEN_CENTER_X
                        val cy = bounds?.let { (it[1] + it[3]) / 2 } ?: SCREEN_CENTER_Y
                        listOf(cx, cy, cx + move.deltaX, cy + move.deltaY)
                    }
                }
                expect(tr)
                Action(kind = "ui.swipe", x = x, y = y, toX = toX, toY = toY)
            }
            else -> null
        }
    }

    private fun expect(tr: AnchorTransition) {
        // trust the expected state next step while its landmarks hold
        current = tr.to
        calls += tr.to
        // The executor's after-observation can catch the screen mid-transition;
        // give it re-observations within the transition's settling budget. A
        // re-observation costs one turn step, so the budget is capped at
        // MAX_SETTLE_ROUNDS even when wait_ms asks for more: a screen that
        // needs longer than that hands the step to the model instead of
        // spending the turn's step budget on observing.
        settle = true
        settleBudget = if (tr.waitMs > 0) minOf(MAX_SETTLE_ROUNDS, 1 + tr.waitMs / SETTLE_ROUND_MS) else 1
        settleRounds = 0
    }

    /** One re-observation for a step that sets no expected state (the home prelude). */
    private fun settleOnce() {
        settle = true
        settleBudget = 1
        settleRounds = 0
    }

    /** A destructive or outward step is a question, never a silent tap. */
    private fun ask(chosen: AnchorApp, state: AnchorState, tr: AnchorTransition): DecisionOutcome {
        val what = when {
            tr.outward -> "The draft is ready. Send the email to ${variables["to_address"].orEmpty()}?"
            else -> "Ready to ${ScreenMatcher.fill(tr.target, variables)} (${state.label})?"
        }
        // The option strings are the approval identity: the resume turn's goal
        // must be exactly one of them, so a bare "Yes" typed elsewhere cannot
        // claim the step.
        val yes = if (tr.outward) "Yes, send it" else "Yes, go ahead"
        val no = if (tr.outward) "No, don't send" else "No, cancel"
        approvals?.offer(
            AnchorApproval(
                appName = chosen.name,
                mission = goal,
                kind = kind,
                variables = variables.toMap(),
                state = state.id,
                transition = tr,
                sentBefore = if (tr.outward) sentBefore else null,
                yes = yes,
                no = no,
            ),
        )
        return DecisionOutcome(
            Decision.Ask("$what Nothing was done yet. Go ahead?", listOf(yes, no)),
            policy = name,
        )
    }

    private fun finished(chosen: AnchorApp, state: AnchorState, nodes: List<FlatNode>): DecisionOutcome {
        // A chained prompt's first leg ends here; the answer belongs to the
        // second leg, so hand the turn over instead of saying the first "done".
        if (chain != null && !chainStarted) return startChain()
        val outcome = chosen.outcomes[state.id]
        val spec = chosen.collect
        if (outcome == null && spec != null && state.id in spec.states) {
            // Read the whole list: scroll while new rows keep coming (Shira: a
            // search returns every match, not the first one).
            val fresh = ScreenMatcher.listRows(nodes, spec).count { row ->
                listedKeys.add(spec.fields.keys.map { row[it].orEmpty() }) && listed.add(row)
            }
            val more = listPages == 0 || fresh > 0
            if (more && listed.size < spec.max && listPages < minOf(spec.maxScrolls, MAX_LIST_SCROLLS)) {
                listPages++
                return act(Action(kind = "ui.scroll", direction = "down"))
            }
        }
        val say = when {
            outcome == "NOT_FOUND" && variables["folder"] != null -> "Nothing in ${variables["folder"]}."
            outcome == "NOT_FOUND" -> "Nothing matches '${variables["query"].orEmpty()}'."
            outcome != null -> "$outcome at ${state.label}."
            spec != null && state.id in spec.states -> listAnswer(state, spec)
            else -> "Done: ${state.label}."
        }
        return DecisionOutcome(Decision.Say(say), policy = name)
    }

    private fun listAnswer(state: AnchorState, spec: ListSpec): String {
        val shown = listed.take(spec.max)
        val head = when {
            shown.isEmpty() -> "No mail in ${state.label}."
            listed.size >= spec.max -> "The first ${shown.size} emails (${state.label}):"
            else -> "${shown.size} email(s) (${state.label}):"
        }
        val lines = shown.mapIndexed { i, row ->
            "${i + 1}. " + spec.fields.keys.mapNotNull { row[it] }.joinToString(" · ")
        }
        return (listOf(head) + lines).joinToString("\n")
    }

    private fun act(action: Action, then: String? = null): DecisionOutcome {
        lastReason = ""
        return DecisionOutcome(Decision.Act(action, then), policy = name)
    }

    private fun pass(why: String): DecisionOutcome {
        lastReason = why
        return DecisionOutcome(Decision.NoPath, policy = name, handoffs = listOf("$name: $why"))
    }

    private companion object {
        /** A turn has 14 steps (LoopConfig); the scrolls must leave room for the path to the list. */
        const val MAX_LIST_SCROLLS = 5

        /** The Gmail mission kind whose Send is gated and proven (app.json kind "send"). */
        const val SEND_KIND = "send"

        const val NONE = ""
        const val BEFORE = "before"
        const val AFTER = "after"
        const val SEARCH = "search"
        const val TYPE = "type"
        const val SUBMIT = "submit"
        const val READ = "read"
        const val BACK = "back"

        /** How many backs may return from the Sent search before giving up. */
        const val SNAPSHOT_BACKS = 4

        /** A lazily-rendered screen gets at most this many re-observations. */
        const val MAX_SETTLE_ROUNDS = 4

        /** One settle round covers this many milliseconds of a wait budget. */
        const val SETTLE_ROUND_MS = 3000

        /** The fallback swipe anchor when a move has no resolved node. */
        const val SCREEN_CENTER_X = 540
        const val SCREEN_CENTER_Y = 1200
    }

    // The Sent fingerprint lifecycle, kept separate from the mission variables.
    private var sentPhase: String = NONE
    private var sentStep: String = SEARCH
    private var sentBacks = 0
    private var snapshotRows: List<String> = emptyList()
    private var sentBefore: List<String>? = null
    private var proofBefore: List<String>? = null
}
