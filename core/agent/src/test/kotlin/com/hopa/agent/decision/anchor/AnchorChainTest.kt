package com.hopa.agent.decision.anchor

import com.hopa.agent.decision.Decision
import com.hopa.agent.decision.DecisionInput
import com.hopa.contracts.turn.TurnContext
import com.hopa.contracts.wire.Observation
import com.hopa.contracts.wire.ObservationNode
import com.hopa.contracts.wire.ScreenSize
import com.hopa.decision.anchor.AnchorApp
import com.hopa.decision.anchor.AnchorCatalog
import com.hopa.decision.anchor.AnchorGraph
import com.hopa.decision.anchor.AnchorRule
import com.hopa.decision.anchor.AnchorState
import com.hopa.decision.anchor.AnchorTransition
import com.hopa.decision.anchor.ChainSpec
import com.hopa.decision.anchor.Condition
import com.hopa.decision.anchor.MissionParser
import com.hopa.decision.anchor.MissionSpec
import com.hopa.decision.anchor.ScreenMatcher
import com.hopa.decision.anchor.Selector
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.time.LocalDate

/**
 * One prompt, two apps: the first leg's mission declares a `"then"`, and the
 * policy hands the turn to the second app's own mission instead of answering
 * after the first leg.
 */
class AnchorChainTest {
    private companion object {
        const val MAPS = "com.google.android.apps.maps"
        const val CAL = "com.google.android.calendar"
        const val ID = "com.google.android.calendar:id/"
        val NOW = LocalDate.of(2026, 11, 29)
        const val PROMPT = "navigate from Haharash 4 Hod Hasharon to Menahem Begin 48 by car " +
            "then add Dinner with Dana to my calendar on 12/10/2026"
        const val GOAL = "go Dinner with Dana on 12/10/2026"
    }

    private fun screen(app: String, vararg nodes: ObservationNode) = Observation(
        id = "obs",
        timestamp = 0,
        screenSize = ScreenSize(1080, 2400),
        app = app,
        tree = ObservationNode(ref = "e0", type = "root", children = nodes.toList()),
    )

    /** The month home the calendar anchor starts from (same tree as the add-event test). */
    private fun calendarHome() = screen(
        CAL,
        ObservationNode(ref = "h1", id = ID + "date_picker_button", description = "December", clickable = true),
        ObservationNode(description = "Sunday 01 November 2026, Open Schedule View"),
        ObservationNode(ref = "h2", description = "Creation menu", clickable = true),
    )

    @Test
    fun `the maps chain prompt parses into a calendar mission`() {
        val maps = AnchorCatalog.load(listOf("maps")).single()
        val parsed = MissionParser.parse(maps, PROMPT)

        assertEquals("OK", parsed.status, parsed.reason)
        assertEquals("navigate", parsed.kind)
        assertEquals("Haharash 4 Hod Hasharon", parsed.variables["src"])
        assertEquals("Menahem Begin 48", parsed.variables["dst"])
        assertEquals("car", parsed.variables["bymode"])
        assertEquals("Dinner with Dana", parsed.variables["title"])
        assertEquals("12/10/2026", parsed.variables["date"])

        val link = requireNotNull(parsed.spec?.then) { "the maps mission has no then" }
        assertEquals("Google Calendar", link.app)
        val calendar = AnchorCatalog.load(listOf("calendar")).single()
        val second = MissionParser.parse(calendar, ScreenMatcher.fill(link.mission, parsed.variables))
        assertEquals("OK", second.status, second.reason)
        assertEquals("add_event", second.kind)
        assertEquals("Dinner with Dana", second.variables["title"])
        assertEquals("12/10/2026", second.variables["date"])
    }

    @Test
    fun `a finished first leg launches the second app with its own mission`() {
        val one = oneApp()
        val calendar = AnchorCatalog.load(listOf("calendar")).single()
        val p = AnchorDecisionPolicy(GOAL, listOf(one, calendar), now = NOW)

        // Another app in front: launch the first leg's app.
        val launch = p.decide(screen("com.android.launcher")) as Decision.Act
        assertEquals("ui.launch", launch.action.kind)
        assertEquals("com.one", launch.action.app)

        // The first screen: the rule picks the route state.
        val tap = p.decide(
            screen(
                "com.one",
                ObservationNode(ref = "n1", text = "Home"),
                ObservationNode(ref = "n2", description = "Go", clickable = true),
            ),
        ) as Decision.Act
        assertEquals("ui.tap", tap.action.kind)
        assertEquals("n2", tap.action.ref)

        // The final state of the first leg: the turn does not end, the calendar
        // is launched and the templated add-event mission is adopted.
        val second = p.decide(screen("com.one", ObservationNode(ref = "n3", text = "Route"))) as Decision.Act
        assertEquals("ui.launch", second.action.kind)
        assertEquals(CAL, second.action.app)

        // The calendar home shows the add-event flow running (the chain mission
        // was parsed, not the maps prompt).
        val fab = p.decide(calendarHome()) as Decision.Act
        assertEquals("ui.tap", fab.action.kind)
        assertEquals("h2", fab.action.ref)
    }

    @Test
    fun `a leg without a then still answers on its own`() {
        val one = oneApp(then = null)
        val p = AnchorDecisionPolicy(GOAL, listOf(one), now = NOW)
        p.decide(screen("com.android.launcher"))
        p.decide(
            screen(
                "com.one",
                ObservationNode(ref = "n1", text = "Home"),
                ObservationNode(ref = "n2", description = "Go", clickable = true),
            ),
        )
        val say = p.decide(screen("com.one", ObservationNode(ref = "n3", text = "Route"))) as Decision.Say
        assertEquals("Done: Route.", say.answer)
    }

    /** A two-screen app whose one mission hands off to the calendar. */
    private fun oneApp(then: ChainSpec? = ChainSpec("Google Calendar", "add \${title} to my calendar on \${date}")): AnchorApp {
        val go = AnchorState(
            id = "s1",
            label = "Home",
            final = false,
            priority = 10,
            conditions = listOf(Condition("text", listOf("Home"))),
            transitions = listOf(
                AnchorTransition(
                    to = "s2",
                    op = "click",
                    target = "Go",
                    find = Selector(by = "desc", value = "Go"),
                    text = null,
                    key = null,
                    approval = false,
                ),
            ),
        )
        val route = AnchorState(
            id = "s2",
            label = "Route",
            final = true,
            priority = 10,
            conditions = listOf(Condition("text", listOf("Route"))),
            transitions = emptyList(),
        )
        val mission = MissionSpec(
            kind = "go",
            pattern = Regex("^go (?<title>.+) on (?<date>\\d+/\\d+/\\d+)$", RegexOption.IGNORE_CASE),
            groups = listOf("title", "date"),
            uniqueWords = emptyList(),
            fields = mapOf("title" to "text", "date" to "text"),
            then = then,
        )
        return AnchorApp(
            name = "one",
            packageName = "com.one",
            homeState = "s1",
            missions = listOf(mission),
            finishStates = setOf("s2"),
            outcomes = emptyMap(),
            labelCues = emptyMap(),
            graph = AnchorGraph(mapOf("s1" to go, "s2" to route)),
            rules = listOf(
                AnchorRule(
                    id = "r1",
                    decision = "s2",
                    intentKind = "mission_kind",
                    intentValues = listOf("go"),
                    progressKind = "last_call",
                    progressValue = "s1",
                    probability = 0.9,
                    description = "go mission at the home screen -> the route",
                ),
            ),
        )
    }

    private fun AnchorDecisionPolicy.decide(observation: Observation): Decision = runBlocking {
        decide(DecisionInput(context = TurnContext(goal = GOAL), observation = observation, step = 0)).decision
    }
}
