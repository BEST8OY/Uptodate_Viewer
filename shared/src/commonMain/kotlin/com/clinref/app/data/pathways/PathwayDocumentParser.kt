package com.clinref.app.data.pathways

import com.clinref.app.domain.pathways.ChoiceOption
import com.clinref.app.domain.pathways.DecisionOption
import com.clinref.app.domain.pathways.ExtensionConnection
import com.clinref.app.domain.pathways.ExtensionInnerNode
import com.clinref.app.domain.pathways.MatrixResponseOption
import com.clinref.app.domain.pathways.MatrixRowOption
import com.clinref.app.domain.pathways.NodeLayout
import com.clinref.app.domain.pathways.NodePosition
import com.clinref.app.domain.pathways.PathwayDocument
import com.clinref.app.domain.pathways.PathwayExtension
import com.clinref.app.domain.pathways.PathwayHtmlSanitizer
import com.clinref.app.domain.pathways.PathwayNode
import com.clinref.app.domain.pathways.PathwayResource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Pure Kotlin parser extracting the final `window.inlineDt = "..."` payload from a
 * `utdpathways.db` `Docs.doc` HTML document into typed [PathwayDocument] models.
 *
 * Deliberately ignores the HTML `<script>` header (which contains stale `uiProperties`,
 * `idToken`, account/email metadata, and Pendo analytics configs) and drops any unknown
 * JSON keys so no account metadata or PII can enter domain models.
 */
object PathwayDocumentParser {
    private val json = Json { ignoreUnknownKeys = true }
    private val inlineDtRegex = Regex("""window\.inlineDt\s*=\s*"""")

    /** Extracts the last `window.inlineDt = "..."` string literal and decodes JS escapes. */
    fun extractLastInlineDtJson(docHtml: String): String {
        val lastMatch = inlineDtRegex.findAll(docHtml).lastOrNull()
            ?: throw IllegalArgumentException("No window.inlineDt assignment found in pathway document")

        val start = lastMatch.range.last + 1
        var i = start
        val n = docHtml.length
        while (i < n) {
            when (docHtml[i]) {
                '\\' -> i += 2
                '"' -> return decodeJsString(docHtml.substring(start, i))
                else -> i++
            }
        }
        throw IllegalArgumentException("Unterminated window.inlineDt string literal")
    }

    internal fun decodeJsString(raw: String): String {
        val out = StringBuilder(raw.length)
        var i = 0
        val n = raw.length
        while (i < n) {
            val c = raw[i]
            if (c == '\\' && i + 1 < n) {
                when (val next = raw[i + 1]) {
                    '\\' -> { out.append('\\'); i += 2 }
                    '"' -> { out.append('"'); i += 2 }
                    '\'' -> { out.append('\''); i += 2 }
                    '/' -> { out.append('/'); i += 2 }
                    'n' -> { out.append('\n'); i += 2 }
                    'r' -> { out.append('\r'); i += 2 }
                    't' -> { out.append('\t'); i += 2 }
                    'b' -> { out.append('\b'); i += 2 }
                    'f' -> { out.append('\u000C'); i += 2 }
                    'u' -> {
                        if (i + 5 < n) {
                            val code = raw.substring(i + 2, i + 6).toIntOrNull(16)
                            if (code != null) {
                                out.append(code.toChar())
                                i += 6
                            } else {
                                out.append(next)
                                i += 2
                            }
                        } else {
                            out.append(next)
                            i += 2
                        }
                    }
                    'x' -> {
                        if (i + 3 < n) {
                            val code = raw.substring(i + 2, i + 4).toIntOrNull(16)
                            if (code != null) {
                                out.append(code.toChar())
                                i += 4
                            } else {
                                out.append(next)
                                i += 2
                            }
                        } else {
                            out.append(next)
                            i += 2
                        }
                    }
                    else -> { out.append(next); i += 2 }
                }
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    fun parseFromDocHtml(docHtml: String): PathwayDocument {
        val jsonText = extractLastInlineDtJson(docHtml)
        return parseFromJson(jsonText)
    }

    fun parseFromJson(jsonText: String): PathwayDocument {
        val root = json.parseToJsonElement(jsonText) as? JsonObject
            ?: throw IllegalArgumentException("Pathway inlineDt root must be a JSON object")

        val nodesObj = root["nodes"] as? JsonObject ?: JsonObject(emptyMap())
        val nodes = LinkedHashMap<String, PathwayNode>(nodesObj.size)
        for ((key, value) in nodesObj) {
            val obj = value as? JsonObject ?: continue
            val node = parseNode(key, obj) ?: continue
            nodes[key] = node
        }

        val resourcesObj = root["resources"] as? JsonObject ?: JsonObject(emptyMap())
        val resources = LinkedHashMap<String, PathwayResource>(resourcesObj.size)
        for ((key, value) in resourcesObj) {
            val obj = value as? JsonObject ?: continue
            resources[key] = parseResource(key, obj)
        }

        return PathwayDocument(
            id = root.str("id"),
            rootNodeId = root.str("rootNodeId"),
            title = PathwayHtmlSanitizer.stripToPlainText(root.str("title")),
            lastModifiedDate = root.str("lastModifiedDate"),
            version = root.str("version"),
            snapshot = root.str("snapshot"),
            nodes = nodes,
            resources = resources
        )
    }

    private fun parseNode(fallbackId: String, obj: JsonObject): PathwayNode? {
        val id = obj.str("id").ifEmpty { fallbackId }
        return when (obj.str("type")) {
            "rootNode" -> PathwayNode.RootNode(
                id = id,
                title = obj.str("title"),
                contentId = obj.str("contentId"),
                lastModifiedDate = obj.str("lastModifiedDate")
            )
            "contentNode" -> PathwayNode.ContentNode(
                id = id,
                title = obj.str("title"),
                shortTitle = obj.str("shortTitle"),
                childrenIds = obj.strList("childrenIds"),
                parentIds = obj.strList("parentIds"),
                extensionIds = obj.strList("extensionIds"),
                displayedResourceIds = obj.strList("displayedResourceIds"),
                resourceIds = obj.strList("resourceIds"),
                questionForChildren = obj.str("questionForChildren"),
                isDefaultQuestionForChildren = obj.bool("isDefaultQuestionForChildren"),
                isDefaultTitle = obj.bool("isDefaultTitle"),
                isChildrenHidden = obj.bool("isChildrenHidden"),
                isCollapsed = obj.bool("isCollapsed"),
                isCustomSummary = obj.bool("isCustomSummary"),
                hideQuestionAnswersBlock = obj.bool("hideQuestionAnswersBlock"),
                isSubtreeRoot = obj.bool("isSubtreeRoot"),
                comment = obj.str("comment"),
                variable = obj.str("variable"),
                layout = parseLayout(obj["layout"] as? JsonObject)
            )
            "contentLink" -> PathwayNode.ContentLink(
                id = id,
                title = obj.str("title"),
                shortLabel = obj.str("shortLabel"),
                from = obj.str("from"),
                to = obj.str("to"),
                autoRouteFormula = obj.str("autoRouteFormula"),
                isAutoRouteEnabled = obj.bool("isAutoRouteEnabled"),
                isAutoRouteExpressionEnabled = obj.boolOrNull("isAutoRouteExpressionEnabled"),
                isDefaultTitle = obj.bool("isDefaultTitle"),
                resourceIds = obj.strList("resourceIds"),
                variable = obj.str("variable")
            )
            "extensionNode" -> {
                val extObj = obj["extension"] as? JsonObject ?: return null
                val ext = parseExtension(extObj) ?: return null
                PathwayNode.ExtensionNode(
                    id = id,
                    title = obj.str("title"),
                    extension = ext
                )
            }
            "extensionLink" -> PathwayNode.ExtensionLink(
                id = id,
                title = obj.str("title"),
                from = obj.str("from"),
                to = obj.str("to"),
                enableFormula = obj.bool("enableFormula"),
                formula = obj.str("formula"),
                isBlockRender = obj.bool("isBlockRender"),
                isSummaryLink = obj.bool("isSummaryLink")
            )
            else -> null
        }
    }

    private fun parseLayout(obj: JsonObject?): NodeLayout {
        if (obj == null) return NodeLayout()
        return NodeLayout(
            width = obj.double("width"),
            height = obj.double("height"),
            offsetNodeByX = obj.double("offsetNodeByX"),
            offsetNodeByY = obj.double("offsetNodeByY"),
            offsetChildrenByY = obj.double("offsetChildrenByY")
        )
    }

    private fun parseExtension(obj: JsonObject): PathwayExtension? {
        val id = obj.str("id")
        val title = obj.str("title")
        val resourceIds = obj.strList("resourceIds")
        return when (obj.str("type")) {
            "content" -> PathwayExtension.Content(
                id = id,
                title = title,
                resourceIds = resourceIds,
                content = obj.str("content"),
                isSearchable = obj.boolOrNull("isSearchable") ?: true
            )
            "orderSet" -> {
                PathwayExtension.OrderSet(
                    id = id,
                    title = title,
                    resourceIds = resourceIds,
                    nodes = parseInnerNodes(obj["nodes"] as? JsonArray),
                    connections = parseConnections(obj["connections"] as? JsonArray)
                )
            }
            "calculator" -> PathwayExtension.Calculator(
                id = id,
                title = title,
                resourceIds = resourceIds,
                nodes = parseInnerNodes(obj["nodes"] as? JsonArray),
                connections = parseConnections(obj["connections"] as? JsonArray)
            )
            else -> null
        }
    }

    private fun parseInnerNodes(arr: JsonArray?): List<ExtensionInnerNode> {
        if (arr == null) return emptyList()
        return arr.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            parseInnerNode(obj)
        }
    }

    private fun parseInnerNode(obj: JsonObject): ExtensionInnerNode? {
        val id = obj.str("id")
        val posObj = obj["position"] as? JsonObject
        val position = NodePosition(
            x = posObj?.double("x") ?: 0.0,
            y = posObj?.double("y") ?: 0.0
        )
        return when (obj.str("type")) {
            "start" -> ExtensionInnerNode.Start(
                id = id,
                position = position,
                description = obj.str("description")
            )
            "endpoint" -> ExtensionInnerNode.Endpoint(
                id = id,
                position = position,
                description = obj.str("description"),
                summary = obj.str("summary"),
                summarySkipped = obj.str("summarySkipped"),
                summaryUncompleted = obj.str("summaryUncompleted"),
                decisionSummaryCompleted = obj.str("decisionSummaryCompleted"),
                decisionSummarySkipped = obj.str("decisionSummarySkipped"),
                useCalculatorSummaries = obj.bool("useCalculatorSummaries"),
                useSkippedSummaryAsDecisionSummary = obj.bool("useSkippedSummaryAsDecisionSummary")
            )
            "info" -> ExtensionInnerNode.Info(
                id = id,
                position = position,
                title = obj.str("title"),
                label = obj.str("label"),
                name = obj.str("name"),
                text = obj.str("text"),
                description = obj.str("description"),
                indent = obj.int("indent"),
                viewWidth = obj.str("viewWidth")
            )
            "text" -> ExtensionInnerNode.TextValue(
                id = id,
                position = position,
                title = obj.str("title"),
                label = obj.str("label"),
                name = obj.str("name"),
                text = obj.str("text"),
                description = obj.str("description"),
                value = obj.str("value"),
                variable = obj.str("variable")
            )
            "textInput" -> ExtensionInnerNode.TextInput(
                id = id,
                position = position,
                title = obj.str("title"),
                text = obj.str("text"),
                description = obj.str("description"),
                placeholder = obj.str("placeholder"),
                required = obj.bool("required"),
                variable = obj.str("variable"),
                blockRender = obj.bool("blockRender")
            )
            "input" -> ExtensionInnerNode.NumberInput(
                id = id,
                position = position,
                title = obj.str("title"),
                label = obj.str("label"),
                name = obj.str("name"),
                text = obj.str("text"),
                description = obj.str("description"),
                hint = obj.str("hint"),
                placeholder = obj.str("placeholder"),
                required = obj.bool("required"),
                variable = obj.str("variable"),
                isNumericalType = obj.boolOrNull("isNumericalType") ?: true,
                defaultUnit = obj.str("defaultUnit"),
                minRangeValue = obj.doubleOrNullFlexible("minRangeValue"),
                maxRangeValue = obj.doubleOrNullFlexible("maxRangeValue"),
                format = obj.str("format"),
                blockRender = obj.bool("blockRender")
            )
            "radio" -> ExtensionInnerNode.Radio(
                id = id,
                position = position,
                title = obj.str("title"),
                label = obj.str("label"),
                name = obj.str("name"),
                text = obj.str("text"),
                description = obj.str("description"),
                variable = obj.str("variable"),
                required = obj.bool("required"),
                alignment = obj.str("alignment"),
                style = obj.str("style"),
                category = obj.strOrNull("category"),
                includeInSummary = obj.bool("includeInSummary"),
                indent = obj.int("indent"),
                viewWidth = obj.str("viewWidth"),
                blockRender = obj.bool("blockRender"),
                orderSummary = obj.str("orderSummary"),
                decisionSummary = obj.str("decisionSummary"),
                options = parseChoiceOptions(obj["options"] as? JsonArray)
            )
            "multi" -> ExtensionInnerNode.Multi(
                id = id,
                position = position,
                title = obj.str("title"),
                label = obj.str("label"),
                name = obj.str("name"),
                text = obj.str("text"),
                description = obj.str("description"),
                variable = obj.str("variable"),
                required = obj.bool("required"),
                category = obj.strOrNull("category"),
                includeInSummary = obj.bool("includeInSummary"),
                indent = obj.int("indent"),
                viewWidth = obj.str("viewWidth"),
                blockRender = obj.bool("blockRender"),
                orderSummary = obj.str("orderSummary"),
                decisionSummary = obj.str("decisionSummary"),
                options = parseChoiceOptions(obj["options"] as? JsonArray)
            )
            "decision" -> ExtensionInnerNode.Decision(
                id = id,
                position = position,
                title = obj.str("title"),
                name = obj.str("name"),
                text = obj.str("text"),
                description = obj.str("description"),
                isAdvancedMode = obj.bool("isAdvancedMode"),
                blockRender = obj.bool("blockRender"),
                options = parseDecisionOptions(obj["options"] as? JsonArray)
            )
            "if" -> ExtensionInnerNode.IfBranch(
                id = id,
                position = position,
                title = obj.str("title"),
                label = obj.str("label"),
                name = obj.str("name"),
                text = obj.str("text"),
                description = obj.str("description"),
                expression = obj.str("expression"),
                isUnitMode = obj.bool("isUnitMode"),
                blockRender = obj.bool("blockRender")
            )
            "function" -> ExtensionInnerNode.FunctionNode(
                id = id,
                position = position,
                title = obj.str("title"),
                name = obj.str("name"),
                text = obj.str("text"),
                description = obj.str("description"),
                expression = obj.str("expression"),
                format = obj.str("format"),
                defaultUnit = obj.str("defaultUnit"),
                isUnitMode = obj.bool("isUnitMode")
            )
            "ratingScale" -> ExtensionInnerNode.RatingScale(
                id = id,
                position = position,
                title = obj.str("title"),
                name = obj.str("name"),
                text = obj.str("text"),
                description = obj.str("description"),
                variable = obj.str("variable"),
                blockRender = obj.bool("blockRender"),
                options = parseMatrixRowOptions(obj["options"] as? JsonArray),
                responses = parseMatrixResponses(obj["responses"] as? JsonArray)
            )
            "table" -> ExtensionInnerNode.TableSelect(
                id = id,
                position = position,
                title = obj.str("title"),
                label = obj.str("label"),
                description = obj.str("description"),
                variable = obj.str("variable"),
                blockRender = obj.bool("blockRender"),
                options = parseMatrixRowOptions(obj["options"] as? JsonArray),
                responses = parseMatrixResponses(obj["responses"] as? JsonArray)
            )
            else -> null
        }
    }

    private fun parseChoiceOptions(arr: JsonArray?): List<ChoiceOption> {
        if (arr == null) return emptyList()
        val usedIds = HashSet<String>(arr.size)
        return arr.mapIndexedNotNull { idx, elem ->
            val obj = elem as? JsonObject ?: return@mapIndexedNotNull null
            val rawId = obj.str("id")
            val optionId = if (rawId.isNotEmpty() && usedIds.add(rawId)) {
                rawId
            } else {
                var candidate = "opt_$idx"
                var suffix = 1
                while (!usedIds.add(candidate)) {
                    candidate = "opt_${idx}_${suffix++}"
                }
                candidate
            }
            ChoiceOption(
                id = optionId,
                title = obj.str("title"),
                variable = obj.str("variable"),
                selectedValue = obj.str("selectedValue"),
                notSelectedValue = obj.str("notSelectedValue"),
                isDisabled = obj.bool("isDisabled"),
                disableReason = obj.str("disableReason"),
                isNoneOfAbove = obj.bool("isNoneOfAbove"),
                includeInSummary = obj.bool("includeInSummary"),
                orderSummary = obj.str("orderSummary"),
                decisionSummary = obj.str("decisionSummary"),
                category = obj.strOrNull("category")
            )
        }
    }

    private fun parseDecisionOptions(arr: JsonArray?): List<DecisionOption> {
        if (arr == null) return emptyList()
        return arr.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            DecisionOption(
                id = obj.str("id"),
                label = obj.str("label"),
                value = obj.str("value"),
                isUnitMode = obj.bool("isUnitMode")
            )
        }
    }

    private fun parseMatrixRowOptions(arr: JsonArray?): List<MatrixRowOption> {
        if (arr == null) return emptyList()
        return arr.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            MatrixRowOption(
                id = obj.str("id"),
                title = obj.str("title"),
                rightTitle = obj.str("rightTitle"),
                variable = obj.str("variable")
            )
        }
    }

    private fun parseMatrixResponses(arr: JsonArray?): List<MatrixResponseOption> {
        if (arr == null) return emptyList()
        return arr.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            MatrixResponseOption(
                title = obj.str("title"),
                value = obj.str("value")
            )
        }
    }

    private fun parseConnections(arr: JsonArray?): List<ExtensionConnection> {
        if (arr == null) return emptyList()
        return arr.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val source = obj.str("source")
            val target = obj.str("target")
            if (source.isEmpty() || target.isEmpty()) return@mapNotNull null
            ExtensionConnection(
                id = obj.str("id"),
                source = source,
                target = target
            )
        }
    }

    private fun parseResource(fallbackKey: String, obj: JsonObject): PathwayResource {
        val contentIdRaw = obj["contentId"]
        val contentId = when (contentIdRaw) {
            is JsonPrimitive -> if (contentIdRaw is JsonNull) null else contentIdRaw.content.trim().ifEmpty { null }
            else -> null
        }
        return PathwayResource(
            id = obj.str("id"),
            resourceId = obj.str("resourceId").ifEmpty { fallbackKey },
            resourceType = obj.str("resourceType"),
            title = obj.str("title"),
            text = obj.str("text"),
            content = obj.str("content"),
            url = obj.str("url"),
            contentId = contentId,
            headingReferenceId = obj.strOrNull("headingReferenceId"),
            displayMode = obj.strOrNull("displayMode"),
            displayTag = obj.strOrNull("displayTag"),
            sectionType = obj.strOrNull("sectionType"),
            notificationType = obj.strOrNull("notificationType"),
            status = obj.strOrNull("status"),
            active = obj.boolOrNull("active") ?: true,
            createdDate = obj.str("createdDate"),
            lastModifiedDate = obj.str("lastModifiedDate"),
            expirationDate = obj.str("expirationDate"),
            resourceIds = obj.strList("resourceIds"),
            supportLinks = obj.strList("supportLinks"),
            originalDescription = obj.str("originalDescription"),
            isOriginalDescription = obj.bool("isOriginalDescription"),
            hasSupportLinks = obj.bool("hasSupportLinks")
        )
    }

    private fun JsonObject.str(key: String): String = strOrNull(key).orEmpty()

    private fun JsonObject.strOrNull(key: String): String? {
        val elem = this[key] ?: return null
        return when (elem) {
            is JsonNull -> null
            is JsonPrimitive -> elem.content
            else -> null
        }
    }

    private fun JsonObject.bool(key: String): Boolean = boolOrNull(key) ?: false

    private fun JsonObject.boolOrNull(key: String): Boolean? {
        val elem = this[key] as? JsonPrimitive ?: return null
        if (elem is JsonNull) return null
        elem.booleanOrNull?.let { return it }
        return when (elem.content.trim().lowercase()) {
            "true", "1" -> true
            "false", "0" -> false
            else -> null
        }
    }

    private fun JsonObject.int(key: String): Int {
        val elem = this[key] as? JsonPrimitive ?: return 0
        if (elem is JsonNull) return 0
        return elem.intOrNull ?: elem.content.trim().toIntOrNull() ?: 0
    }

    private fun JsonObject.double(key: String): Double = doubleOrNullFlexible(key) ?: 0.0

    private fun JsonObject.doubleOrNullFlexible(key: String): Double? {
        val elem = this[key] as? JsonPrimitive ?: return null
        if (elem is JsonNull) return null
        return elem.doubleOrNull ?: elem.content.trim().takeIf { it.isNotEmpty() }?.toDoubleOrNull()
    }

    private fun JsonObject.strList(key: String): List<String> {
        val arr = this[key] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { elem ->
            when (elem) {
                is JsonPrimitive -> if (elem is JsonNull) null else elem.content.takeIf { it.isNotEmpty() }
                else -> null
            }
        }
    }
}
