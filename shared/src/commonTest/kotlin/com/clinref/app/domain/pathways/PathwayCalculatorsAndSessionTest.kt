package com.clinref.app.domain.pathways

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PathwayCalculatorsAndSessionTest {

    @Test
    fun `session enforces autoRouteFormula, enableFormula, DAG layout determinism, and snapshot roundtrip`() {
        val calc = PathwayExtension.Calculator(
            id = "calc1",
            title = "Corrected Sodium",
            nodes = listOf(
                ExtensionInnerNode.Start("s"),
                ExtensionInnerNode.NumberInput(
                    id = "na",
                    variable = "current_sodium",
                    minRangeValue = 80.0,
                    maxRangeValue = 134.0
                ),
                ExtensionInnerNode.NumberInput(
                    id = "glu",
                    variable = "current_glucose",
                    minRangeValue = 125.0,
                    maxRangeValue = 3000.0
                ),
                ExtensionInnerNode.FunctionNode(
                    id = "fn",
                    expression = "$(corrected_serum_sodium) = round($(current_sodium) + ((($(current_glucose) - 100)/100)*2), 0)"
                ),
                ExtensionInnerNode.Endpoint(
                    id = "ep",
                    summary = "<p>Corrected: <strong>$(corrected_serum_sodium)</strong></p>"
                )
            ),
            connections = listOf(
                ExtensionConnection("c1", "s:out:0", "na:in"),
                ExtensionConnection("c2", "na:out:0", "glu:in"),
                ExtensionConnection("c3", "glu:out:0", "fn:in"),
                ExtensionConnection("c4", "fn:out:0", "ep:in")
            )
        )
        val extNote = PathwayExtension.Content(id = "note1", content = "<p>High corrected sodium alert</p>")
        val doc = PathwayDocument(
            id = "999",
            rootNodeId = "n1",
            title = "Synthetic Pathway",
            nodes = mapOf(
                "n1" to PathwayNode.ContentNode(
                    id = "n1",
                    title = "Step 1",
                    childrenIds = listOf("l_low", "l_high"),
                    extensionIds = listOf("el_calc", "el_note")
                ),
                "n2" to PathwayNode.ContentNode(id = "n2", title = "Low Branch", parentIds = listOf("n1")),
                "n3" to PathwayNode.ContentNode(id = "n3", title = "High Branch", parentIds = listOf("n1")),
                "l_low" to PathwayNode.ContentLink(
                    id = "l_low",
                    from = "n1",
                    to = "n2",
                    title = "Low",
                    isAutoRouteEnabled = true,
                    autoRouteFormula = "$(corrected_serum_sodium)<135"
                ),
                "l_high" to PathwayNode.ContentLink(
                    id = "l_high",
                    from = "n1",
                    to = "n3",
                    title = "High",
                    isAutoRouteEnabled = true,
                    autoRouteFormula = "$(corrected_serum_sodium)>=135"
                ),
                "el_calc" to PathwayNode.ExtensionLink(id = "el_calc", from = "n1", to = "en_calc"),
                "en_calc" to PathwayNode.ExtensionNode(id = "en_calc", extension = calc),
                "el_note" to PathwayNode.ExtensionLink(
                    id = "el_note",
                    from = "n1",
                    to = "en_note",
                    enableFormula = true,
                    formula = "$(corrected_serum_sodium)>=135"
                ),
                "en_note" to PathwayNode.ExtensionNode(id = "en_note", extension = extNote)
            )
        )

        val session = PathwaySession(doc)
        assertEquals("n1", session.currentNode?.id)
        // Conditional extension hidden until variable meets formula
        assertEquals(listOf("el_calc"), session.getVisibleExtensionLinks("n1").map { it.id })

        // Out-of-range sodium triggers inline validation error and stays IN_PROGRESS
        session.updateInputValue(calc, "na", "150")
        assertTrue(session.getExtensionState("calc1").validationErrors.containsKey("na"))
        assertEquals(ExtensionCompletionStatus.IN_PROGRESS, session.getExtensionState("calc1").status)

        // Valid inputs complete calculator -> 130 + ((500 - 100)/100)*2 = 138
        session.updateInputValue(calc, "na", "130")
        session.updateInputValue(calc, "glu", "500")
        val state = session.getExtensionState("calc1")
        assertEquals(ExtensionCompletionStatus.COMPLETED, state.status)
        assertTrue(state.computedSummaryHtml.contains("138"))
        assertEquals(listOf("el_calc", "el_note"), session.getVisibleExtensionLinks("n1").map { it.id })

        // Auto-route jumps cleanly to n3
        assertEquals(1, session.tryAutoRoute())
        assertEquals("n3", session.currentNode?.id)

        // Serializable snapshot roundtrip preserves exact state
        val json = Json { encodeDefaults = true }
        val encoded = json.encodeToString(session.getSnapshot())
        val restored = PathwaySession(doc, json.decodeFromString(encoded))
        assertEquals("n3", restored.currentNode?.id)
        assertEquals("138", restored.getSnapshot().variables["corrected_serum_sodium"]?.asDisplayString())

        // Layout is strictly deterministic
        val layout1 = PathwayFlowchartLayout.compute(doc)
        val layout2 = PathwayFlowchartLayout.compute(doc)
        assertEquals(layout1, layout2)
    }

    @Test
    fun `if branch uses empirically verified port 1 for true and port 0 for false`() {
        val ext = PathwayExtension.Calculator(
            id = "cat",
            nodes = listOf(
                ExtensionInnerNode.Start("s"),
                ExtensionInnerNode.NumberInput(id = "inp", variable = "cat_score"),
                ExtensionInnerNode.IfBranch(id = "cond", expression = "$(cat_score)&lt;10"),
                ExtensionInnerNode.TextValue(id = "t_false", variable = "verdict", value = "HIGH"),
                ExtensionInnerNode.TextValue(id = "t_true", variable = "verdict", value = "LOW"),
                ExtensionInnerNode.Endpoint(id = "ep", summary = "$(verdict)")
            ),
            connections = listOf(
                ExtensionConnection("c1", "s:out:0", "inp:in"),
                ExtensionConnection("c2", "inp:out:0", "cond:in"),
                ExtensionConnection("c3", "cond:out:0", "t_false:in"),
                ExtensionConnection("c4", "cond:out:1", "t_true:in"),
                ExtensionConnection("c5", "t_false:out:0", "ep:in"),
                ExtensionConnection("c6", "t_true:out:0", "ep:in")
            )
        )
        val doc = PathwayDocument(
            id = "1",
            rootNodeId = "r",
            title = "IF Test",
            nodes = mapOf(
                "r" to PathwayNode.ContentNode(id = "r", extensionIds = listOf("el")),
                "el" to PathwayNode.ExtensionLink(id = "el", from = "r", to = "en"),
                "en" to PathwayNode.ExtensionNode(id = "en", extension = ext)
            )
        )
        val session = PathwaySession(doc)
        session.updateInputValue(ext, "inp", "7")
        assertEquals("LOW", session.getExtensionState("cat").computedSummaryHtml)

        session.updateInputValue(ext, "inp", "14")
        assertEquals("HIGH", session.getExtensionState("cat").computedSummaryHtml)
    }

    @Test
    fun `multi none-of-above option clears other selections and sums numeric values`() {
        val multi = ExtensionInnerNode.Multi(
            id = "m",
            variable = "score",
            options = listOf(
                ChoiceOption(id = "o1", title = "A", variable = "a", selectedValue = "1", notSelectedValue = "0"),
                ChoiceOption(id = "o2", title = "B", variable = "b", selectedValue = "2", notSelectedValue = "0"),
                ChoiceOption(id = "none", title = "None", variable = "n", selectedValue = "0", notSelectedValue = "0", isNoneOfAbove = true)
            )
        )
        val ext = PathwayExtension.OrderSet(
            id = "os",
            nodes = listOf(ExtensionInnerNode.Start("s"), multi, ExtensionInnerNode.Endpoint("ep", summary = "$(score)")),
            connections = listOf(
                ExtensionConnection("1", "s:out:0", "m:in"),
                ExtensionConnection("2", "m:out:0", "ep:in")
            )
        )
        val doc = PathwayDocument(
            id = "2",
            rootNodeId = "r",
            title = "Multi Test",
            nodes = mapOf(
                "r" to PathwayNode.ContentNode(id = "r", extensionIds = listOf("el")),
                "el" to PathwayNode.ExtensionLink(id = "el", from = "r", to = "en"),
                "en" to PathwayNode.ExtensionNode(id = "en", extension = ext)
            )
        )
        val session = PathwaySession(doc)
        session.toggleMultiOption(ext, "m", "o1")
        session.toggleMultiOption(ext, "m", "o2")
        assertEquals("3", session.getSnapshot().variables["score"]?.asDisplayString())

        session.toggleMultiOption(ext, "m", "none")
        assertEquals(setOf("none"), session.getExtensionState("os").multiSelections["m"])
        assertEquals("0", session.getSnapshot().variables["score"]?.asDisplayString())

        session.toggleMultiOption(ext, "m", "o1")
        assertEquals(setOf("o1"), session.getExtensionState("os").multiSelections["m"])
        assertFalse("none" in session.getExtensionState("os").multiSelections["m"].orEmpty())
        assertEquals("1", session.getSnapshot().variables["score"]?.asDisplayString())
    }

    @Test
    fun `session guards disabled radio, preserves shared ownedVariables, handles cycles, and skips cleanly`() {
        val radio = ExtensionInnerNode.Radio(
            id = "r1",
            variable = "shared_var",
            options = listOf(
                ChoiceOption(id = "ok", title = "OK", selectedValue = "10"),
                ChoiceOption(id = "dis", title = "Disabled", selectedValue = "99", isDisabled = true)
            )
        )
        val extA = PathwayExtension.OrderSet(
            id = "extA",
            nodes = listOf(
                ExtensionInnerNode.Start("s"),
                radio,
                ExtensionInnerNode.Endpoint("ep", summary = "$(shared_var)", summarySkipped = "Skipped:$(shared_var)")
            ),
            connections = listOf(
                ExtensionConnection("c1", "s:out:0", "r1:in"),
                ExtensionConnection("c2", "r1:out:0", "ep:in")
            )
        )
        val extB = PathwayExtension.OrderSet(
            id = "extB",
            nodes = listOf(
                ExtensionInnerNode.Start("s"),
                ExtensionInnerNode.Radio(
                    id = "r2",
                    variable = "shared_var",
                    options = listOf(ChoiceOption(id = "b_ok", title = "B", selectedValue = "20"))
                ),
                ExtensionInnerNode.Endpoint("ep", summary = "$(shared_var)")
            ),
            connections = listOf(
                ExtensionConnection("c1", "s:out:0", "r2:in"),
                ExtensionConnection("c2", "r2:out:0", "ep:in")
            )
        )
        val doc = PathwayDocument(
            id = "3",
            rootNodeId = "n1",
            title = "Guards Test",
            nodes = mapOf(
                "n1" to PathwayNode.ContentNode(id = "n1", childrenIds = listOf("l12"), extensionIds = listOf("ea", "eb")),
                "n2" to PathwayNode.ContentNode(id = "n2", childrenIds = listOf("l21")),
                "l12" to PathwayNode.ContentLink(id = "l12", from = "n1", to = "n2"),
                "l21" to PathwayNode.ContentLink(id = "l21", from = "n2", to = "n1"),
                "ea" to PathwayNode.ExtensionLink(id = "ea", from = "n1", to = "ena"),
                "eb" to PathwayNode.ExtensionLink(id = "eb", from = "n1", to = "enb"),
                "ena" to PathwayNode.ExtensionNode(id = "ena", extension = extA),
                "enb" to PathwayNode.ExtensionNode(id = "enb", extension = extB)
            )
        )
        val session = PathwaySession(doc)

        // Disabled radio option is ignored
        session.selectRadioOption(extA, "r1", "dis")
        assertEquals(null, session.getSnapshot().variables["shared_var"])

        // extA writes shared_var=10, then extB writes shared_var=20; resetting extA must NOT delete extB's 20
        session.selectRadioOption(extA, "r1", "ok")
        assertEquals("10", session.getSnapshot().variables["shared_var"]?.asDisplayString())
        session.selectRadioOption(extB, "r2", "b_ok")
        assertEquals("20", session.getSnapshot().variables["shared_var"]?.asDisplayString())
        session.resetExtension(extA)
        assertEquals("20", session.getSnapshot().variables["shared_var"]?.asDisplayString())

        // Skip interpolates against baseVariables (never discarded localVars)
        session.resetExtension(extB)
        session.selectRadioOption(extA, "r1", "ok")
        session.skipExtension(extA)
        assertEquals("Skipped:—", session.getExtensionState("extA").computedSummaryHtml)

        // Cycle back-edge preserves activePathNodeIds.last() == currentNodeId
        assertTrue(session.selectContentLink("l12"))
        assertEquals(listOf("n1", "n2"), session.getSnapshot().activePathNodeIds)
        assertTrue(session.selectContentLink("l21"))
        assertEquals(listOf("n1"), session.getSnapshot().activePathNodeIds)
        assertEquals("n1", session.currentNode?.id)
    }

    @Test
    fun `flowchart layout places multi-parent merge node below its deepest parent`() {
        val doc = PathwayDocument(
            id = "dag",
            rootNodeId = "r",
            title = "DAG",
            nodes = mapOf(
                "r" to PathwayNode.ContentNode(id = "r", childrenIds = listOf("rm", "ra")),
                "a" to PathwayNode.ContentNode(id = "a", childrenIds = listOf("am")),
                "m" to PathwayNode.ContentNode(id = "m"),
                "rm" to PathwayNode.ContentLink(id = "rm", from = "r", to = "m"),
                "ra" to PathwayNode.ContentLink(id = "ra", from = "r", to = "a"),
                "am" to PathwayNode.ContentLink(id = "am", from = "a", to = "m")
            )
        )
        val graph = PathwayFlowchartLayout.compute(doc)
        assertEquals(0, graph.nodesById["r"]?.depth)
        assertEquals(1, graph.nodesById["a"]?.depth)
        assertEquals(2, graph.nodesById["m"]?.depth)
    }

    @Test
    fun `getVisibleExtensionLinks excludes summary links by default and collapseFlowchartBreaks flattens titles`() {
        val doc = PathwayDocument(
            id = "sum_test",
            rootNodeId = "n1",
            title = "Summary Filter",
            nodes = mapOf(
                "n1" to PathwayNode.ContentNode(id = "n1", extensionIds = listOf("el_norm", "el_sum")),
                "el_norm" to PathwayNode.ExtensionLink(id = "el_norm", from = "n1", to = "en_norm", isSummaryLink = false),
                "el_sum" to PathwayNode.ExtensionLink(id = "el_sum", from = "n1", to = "en_sum", isSummaryLink = true),
                "en_norm" to PathwayNode.ExtensionNode(id = "en_norm", extension = PathwayExtension.Content("c1", content = "<p>Clinical guidance</p>")),
                "en_sum" to PathwayNode.ExtensionNode(id = "en_sum", extension = PathwayExtension.Content("c2", content = "<p>PE diagnosed: $(pe).</p>"))
            )
        )
        val session = PathwaySession(doc)
        assertEquals(listOf("el_norm"), session.getVisibleExtensionLinks("n1").map { it.id })
        assertEquals(listOf("el_norm", "el_sum"), session.getVisibleExtensionLinks("n1", includeSummaryLinks = true).map { it.id })

        assertEquals(
            "<p>Refer patient for immediate placement of an <strong>IVC filter</strong></p>",
            PathwayHtmlSanitizer.collapseFlowchartBreaks("<p>Refer patient for</p>\n\n<p>immediate placement</p>\n\n<p>of an <strong>IVC<br/>filter</strong></p>")
        )
        val withList = "<p>Title</p><ul><li>Item 1</li><li>Item 2</li></ul>"
        assertEquals(withList, PathwayHtmlSanitizer.collapseFlowchartBreaks(withList))
    }

    @Test
    fun `buildReviewPlan matches UpToDate summary by skipping root, binding node variables, and including skipped summaries`() {
        val os = PathwayExtension.OrderSet(
            id = "os1",
            title = "IVC filter referral",
            nodes = listOf(
                ExtensionInnerNode.Start("s"),
                ExtensionInnerNode.Radio(
                    id = "r1",
                    variable = "ivc_choice",
                    options = listOf(ChoiceOption(id = "o1", title = "Refer", selectedValue = "Refer for IVC filter"))
                ),
                ExtensionInnerNode.Endpoint(
                    "e",
                    summary = "<p>Decision: $(ivc_choice)</p>",
                    decisionSummarySkipped = "<p>IVC filter referral deferred.</p>"
                )
            ),
            connections = listOf(
                ExtensionConnection("c1", "s:out:0", "r1:in"),
                ExtensionConnection("c2", "r1:out:0", "e:in")
            )
        )
        val doc = PathwayDocument(
            id = "plan_test",
            rootNodeId = "root",
            title = "PE Pathway",
            nodes = mapOf(
                "root" to PathwayNode.ContentNode(
                    id = "root",
                    title = "<p>Pathway scope, required tests, warnings, and exclusions</p>",
                    childrenIds = listOf("l_start")
                ),
                "l_start" to PathwayNode.ContentLink(id = "l_start", from = "root", to = "n1", title = "Fill in Option Label"),
                "n1" to PathwayNode.ContentNode(
                    id = "n1",
                    title = "<p>Is PE</p><p>confirmed?</p>",
                    variable = "pe_confirmed",
                    childrenIds = listOf("l12"),
                    extensionIds = listOf("el_pe_sum")
                ),
                "el_pe_sum" to PathwayNode.ExtensionLink(id = "el_pe_sum", from = "n1", to = "en_pe_sum", isSummaryLink = true),
                "en_pe_sum" to PathwayNode.ExtensionNode(
                    id = "en_pe_sum",
                    extension = PathwayExtension.Content("c_pe", content = "<p>PE diagnosed: $(pe_confirmed).</p>")
                ),
                "l12" to PathwayNode.ContentLink(id = "l12", from = "n1", to = "n2", title = "<p>Yes</p>"),
                "n2" to PathwayNode.ContentNode(
                    id = "n2",
                    title = "<p>Place IVC filter</p>",
                    extensionIds = listOf("el_static", "el_os")
                ),
                "el_static" to PathwayNode.ExtensionLink(id = "el_static", from = "n2", to = "en_static", isSummaryLink = true),
                "en_static" to PathwayNode.ExtensionNode(
                    id = "en_static",
                    extension = PathwayExtension.Content("c_static", content = "<p>Do not anticoagulate.</p>")
                ),
                "el_os" to PathwayNode.ExtensionLink(id = "el_os", from = "n2", to = "en_os"),
                "en_os" to PathwayNode.ExtensionNode(id = "en_os", extension = os)
            )
        )

        val session = PathwaySession(doc)
        // Before any clinical decision, root scope step is excluded -> empty plan
        assertTrue(session.buildReviewPlan().isEmpty())

        assertTrue(session.selectContentLink("l_start"))
        // Still unanswered on step 2 -> still empty plan
        assertTrue(session.buildReviewPlan().isEmpty())

        assertTrue(session.selectContentLink("l12"))
        session.selectRadioOption(os, "r1", "o1")

        val plan = session.buildReviewPlan()
        assertEquals(2, plan.size)
        // Step 1 (root) skipped; review plan numbers sequentially starting at 1
        assertEquals(1, plan[0].stepNumber)
        assertEquals(2, plan[1].stepNumber)
        assertEquals("<p>Is PE confirmed?</p>", plan[0].titleHtml)
        // node.variable interpolated into isSummaryLink and redundant Selected: omitted
        kotlin.test.assertNull(plan[0].selectedAnswerHtml)
        assertEquals("<p>PE diagnosed: Yes.</p>", plan[0].summaryItems.single().htmlContent)
        assertEquals(2, plan[1].summaryItems.size)
        assertEquals("IVC filter referral", plan[1].summaryItems[1].label)

        // Skipping order set still appears in Review Plan with (Skipped) label
        session.skipExtension(os)
        val skippedPlan = session.buildReviewPlan()
        val skippedItem = skippedPlan[1].summaryItems.last()
        assertEquals("IVC filter referral (Skipped)", skippedItem.label)
        assertTrue(skippedItem.htmlContent.contains("deferred"))

        val copied = session.formatReviewPlanPlainText()
        assertTrue(copied.contains("PE Pathway"))
        assertTrue(copied.contains("PE diagnosed: Yes."))
        assertTrue(copied.contains("Do not anticoagulate."))
    }
}
