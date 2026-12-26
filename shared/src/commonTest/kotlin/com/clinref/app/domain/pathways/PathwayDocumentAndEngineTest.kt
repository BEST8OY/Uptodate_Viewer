package com.clinref.app.domain.pathways

import com.clinref.app.data.pathways.PathwayDocumentParser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PathwayDocumentAndEngineTest {

    @Test
    fun `extractLastInlineDtJson skips stale earlier inlineDt and HTML PII header`() {
        val html = """
            <html>
            <head>
                <script>
                    var uiProperties = {"brand":"utd"};
                    var idToken = {"email":"secret@example.com","userId":"uptodate:999"};
                    window.inlineDt = "{\"id\":\"old\",\"rootNodeId\":\"r0\",\"title\":\"Stale\"}";
                </script>
            </head>
            <body>
                <script>
                    window.inlineDt = "{\"id\":\"120063\",\"rootNodeId\":\"n1\",\"title\":\"O\'Brien test\",\"nodes\":{},\"resources\":{}}";
                </script>
            </body>
            </html>
        """.trimIndent()

        val doc = PathwayDocumentParser.parseFromDocHtml(html)
        assertEquals("120063", doc.id)
        assertEquals("n1", doc.rootNodeId)
        assertEquals("O'Brien test", doc.title)
        assertFalse(doc.toString().contains("secret@example.com"))
        assertFalse(doc.toString().contains("idToken"))
    }

    @Test
    fun `expression engine evaluates all four audited functions and decimal-safe equality`() {
        val vars = mapOf(
            "current_sodium" to PathwayValue.NumberValue(130.0),
            "current_glucose" to PathwayValue.NumberValue(500.0),
            "terms_score" to PathwayValue.NumberValue(0.0),
            "wells_DVT" to PathwayValue.NumberValue(3.0),
            "wells_other" to PathwayValue.NumberValue(1.5),
            "wells_features" to PathwayValue.NumberValue(0.0),
            "age_relative_crc" to PathwayValue.NumberValue(50.0),
            "age_relative_ap" to PathwayValue.NumberValue(45.0),
            "p1" to PathwayValue.NumberValue(0.1),
            "p2" to PathwayValue.NumberValue(0.1),
            "p3" to PathwayValue.NumberValue(0.1),
            "any_prandial_hypo" to PathwayValue.StringValue("Maybe")
        )

        val na = PathwayExpressionEngine.evaluateAssignment(
            "$(corrected_serum_sodium) = round($(current_sodium) + ((($(current_glucose) - 100)/100)*2), 0)",
            vars
        )
        assertEquals("corrected_serum_sodium", na?.first)
        assertEquals("138", na?.second?.asDisplayString())

        val vbac = PathwayExpressionEngine.evaluateAssignment(
            "$(VBAC_score) = round(exp($(terms_score))/(1+exp($(terms_score)))*100, 0)/100",
            vars
        )
        assertEquals("VBAC_score", vbac?.first)
        assertEquals("0.5", vbac?.second?.asDisplayString())

        val wells = PathwayExpressionEngine.evaluateAssignment(
            "$(wells_score) = tfFormat($(wells_DVT) + $(wells_other) + $(wells_features),1)",
            vars
        )
        assertEquals("wells_score", wells?.first)
        assertEquals("4.5", wells?.second?.asDisplayString())

        assertTrue(PathwayExpressionEngine.evaluateBoolean("smallerEq($(age_relative_crc) -10, $(age_relative_ap))", vars))
        assertTrue(PathwayExpressionEngine.evaluateBoolean("($(p1) + $(p2) + $(p3)) == 0.3", vars))
        assertTrue(PathwayExpressionEngine.evaluateBoolean("$(current_glucose)&gt;=500 and\u00A0$(current_sodium)&lt;135", vars))
        assertTrue(PathwayExpressionEngine.evaluateBoolean("$(any_prandial_hypo)!=\"Yes\" and\u00A0$(any_prandial_hypo)!=\"No\"", vars))
        assertFalse(PathwayExpressionEngine.evaluateBoolean("\$bilir", vars))
    }

    @Test
    fun `html sanitizer strips scripts, event handlers, and unsafe urls while keeping popups and refs`() {
        val raw = """
            <script>alert('xss')</script>
            <p onclick="evil()">Start <span class="tf-info-popup" tf-resource-id="pop1"><a href="utdpathway://infoPopup--.html">details</a></span>
            and <span class="tf-content-reference" tf-resource-id="r1"><a href="utdpathway://utd-DRG-93383-H00#H00.html">Furosemide</a></span>
            and <span data-type="mention" data-id="score">$(score)</span>
            <a href="javascript:alert(1)">bad</a></p>
            <details data-default-collapse="true"><summary>More info</summary><ul><li data-indent="1">Item &ge;10</li></ul></details>
            <table><tbody><tr><td>H1</td><td>H2</td></tr><tr><td>A<sub>2</sub></td><td>B<sup>2</sup></td></tr></tbody></table>
        """.trimIndent()

        val blocks = PathwayHtmlSanitizer.parseBlocks(raw)
        assertEquals(3, blocks.size)
        val p = assertIs<PathwayHtmlSanitizer.Block.Paragraph>(blocks[0])
        val links = p.inlines.filterIsInstance<PathwayHtmlSanitizer.Inline.Link>()
        assertEquals(2, links.size)
        assertTrue(links[0].reference.isPopup)
        assertEquals("pop1", links[0].reference.resourceId)
        assertFalse(links[1].reference.isPopup)
        assertEquals("r1", links[1].reference.resourceId)
        assertEquals(1, p.inlines.filterIsInstance<PathwayHtmlSanitizer.Inline.Mention>().size)

        val plain = PathwayHtmlSanitizer.stripToPlainText(raw)
        assertFalse(plain.contains("alert"))
        assertFalse(plain.contains("evil"))
        assertTrue(plain.contains("≥10"))

        val details = assertIs<PathwayHtmlSanitizer.Block.DetailsBlock>(blocks[1])
        assertFalse(details.defaultOpen)
        val table = assertIs<PathwayHtmlSanitizer.Block.TableBlock>(blocks[2])
        assertEquals(2, table.rows.size)
    }

    @Test
    fun `link resolver handles all schemes, H00 normalization, pathway-typed utd-MED, images, and missing ids`() {
        val resolver = PathwayLinkResolver(
            hasTopic = { it in setOf("93383", "113470", "547") },
            hasGraphic = { it in setOf("51974", "117290", "120017") },
            hasPathway = { it in setOf("120430", "120055") }
        )
        val doc = PathwayDocument(
            id = "120323",
            rootNodeId = "r",
            title = "Test",
            resources = mapOf(
                "pop" to PathwayResource(
                    resourceId = "pop",
                    resourceType = "infoPopup",
                    title = "Equations",
                    content = "<p>Formula body</p>"
                ),
                "medPath" to PathwayResource(
                    resourceId = "medPath",
                    resourceType = "utd-MED",
                    contentId = "120430",
                    url = "https://www.uptodate.com/pathway/120430?source=icg"
                ),
                "lab" to PathwayResource(
                    resourceId = "lab",
                    resourceType = "utd-LabI",
                    contentId = "113470",
                    headingReferenceId = "H00"
                ),
                "missingMed" to PathwayResource(
                    resourceId = "missingMed",
                    resourceType = "utd-MED",
                    contentId = "109527",
                    url = "https://editorial00p/Topic/OpenTopic.aspx?view=web&TopicID=109527&Bookmark=H00"
                )
            )
        )

        val popup = assertIs<PathwayLinkTarget.InfoPopup>(
            resolver.resolve(PathwayLinkReference(href = "utdpathway://infoPopup--.html", resourceId = "pop"), doc)
        )
        assertEquals("Equations", popup.title)

        val medToPathway = assertIs<PathwayLinkTarget.NativePathway>(
            resolver.resolve(PathwayLinkReference(resourceId = "medPath"), doc)
        )
        assertEquals("120430", medToPathway.pathwayId)

        val labTopic = assertIs<PathwayLinkTarget.NativeTopic>(
            resolver.resolve(PathwayLinkReference(resourceId = "lab"), doc)
        )
        assertEquals("113470", labTopic.topicId)
        assertNull(labTopic.sectionId)

        assertIs<PathwayLinkTarget.Unavailable>(
            resolver.resolve(PathwayLinkReference(resourceId = "missingMed"), doc)
        )
        assertEquals(
            PathwayLinkTarget.NativeTopic("547", "H123", "Topic"),
            resolver.resolveHref("utdpathway://utd-MED-547-H123#H123.html", "Topic")
        )
        assertEquals(
            PathwayLinkTarget.NativeGraphic("51974", "Fig"),
            resolver.resolveHref("utdpathway://utd-Graphic-51974-.html", "Fig")
        )
        assertEquals(
            PathwayLinkTarget.NativeGraphic("117290", "Img"),
            resolver.resolveHref("https://www.uptodate.com/contents/image?imageKey=CARD%2F117290&topicKey=CARD%2F3497", "Img")
        )
        assertEquals(
            PathwayLinkTarget.NativePathway("120055", "120055.html"),
            resolver.resolveHref("120055.html")
        )
        assertIs<PathwayLinkTarget.Unavailable>(resolver.resolveHref("120416.html"))
        assertIs<PathwayLinkTarget.BlockedExternal>(resolver.resolveHref("https://www.cdc.gov/example"))
        assertEquals(
            PathwayLinkTarget.NativeTopic("547", "H12", "Editorial"),
            resolver.resolveHref("https://editorial00p/Topic/OpenTopic.aspx?Bookmark=H12&TopicID=547", "Editorial")
        )
    }

    @Test
    fun `expression engine supports fallback syntax, dotted vars, single-pass interpolation, entities, and rounding parity`() {
        val vars = mapOf(
            "a.b-c" to PathwayValue.StringValue("$(other)"),
            "other" to PathwayValue.StringValue("SHOULD_NOT_EXPAND")
        )
        assertEquals("$(other)", PathwayExpressionEngine.interpolateVariables("$(a.b-c)", vars))
        assertEquals("≥3", PathwayExpressionEngine.interpolateVariables("$(chads_score_female|\"≥3\")", emptyMap()))
        assertEquals("≥2", PathwayExpressionEngine.interpolateVariables("$(chads_score_male|&quot;&ge;2&quot;)", emptyMap()))
        assertEquals("Delta Δ ¶ ï", decodeHtmlEntities("Delta &Delta; &para; &iuml;"))
        assertEquals("VAL", PathwayExpressionEngine.interpolateVariables("""<span data-id="x" data-type="mention">$(x)</span>""", mapOf("x" to PathwayValue.StringValue("VAL"))))

        // Half-away-from-zero parity between round() and tfFormat()
        assertEquals("3", PathwayExpressionEngine.evaluateAssignment("$(r) = round(2.5, 0)", emptyMap())?.second?.asDisplayString())
        assertEquals("3", formatFixedDecimals(2.5, 0))
        assertEquals("0.1", formatFixedDecimals(0.05, 1))
        assertTrue(formatFixedDecimals(1e9, 10).doesNotContain("9223372036"))
        assertTrue(formatFixedDecimals(1e12, 10).doesNotContain("9223372036"))

        // parseCheck rejects unknown functions
        assertTrue(PathwayExpressionEngine.parseCheck("unknownFn(1)") != null)
        assertFalse(PathwayExpressionEngine.evaluateBoolean("$(unset_a) == $(unset_b)", emptyMap()))
        assertFalse(PathwayValue.StringValue("0.0").asBoolean())
        assertFalse(PathwayValue.StringValue("   ").asBoolean())

        // Sanitizer strips embedded-tab javascript: scheme and flattens nested <a><a>
        val html = """<p><a href="java&#9;script:alert(1)">bad</a> <a href="utdpathway://utd-MED-547-H00#H00.html"><a href="utdpathway://utd-MED-547-H00#H00.html">Asthma</a></a></p>"""
        val p = assertIs<PathwayHtmlSanitizer.Block.Paragraph>(PathwayHtmlSanitizer.parseBlocks(html).single())
        val links = p.inlines.filterIsInstance<PathwayHtmlSanitizer.Inline.Link>()
        assertEquals(1, links.size)
        assertTrue(links.single().inlines.none { it is PathwayHtmlSanitizer.Inline.Link })
    }

    private fun String.doesNotContain(sub: String): Boolean = !this.contains(sub)
}
