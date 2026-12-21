package com.clinref.app.domain.pathways

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow

@Serializable
data class PathwayTocSpecialty(
    val id: Int,
    val name: String,
    val pathways: List<PathwayTocEntry>
)

@Serializable
data class PathwayTocEntry(
    val tocId: Int,
    val docId: Int,
    val pathwayId: String,
    val title: String,
    val path: String,
    val specialtyId: Int,
    val specialtyName: String
)

@Serializable
data class PathwaySummaryItem(
    val docId: Int,
    val pathwayId: String,
    val title: String,
    val path: String,
    val specialties: List<String> = emptyList()
)

@Serializable
data class PathwayDocument(
    val id: String,
    val rootNodeId: String,
    val title: String,
    val lastModifiedDate: String = "",
    val version: String = "",
    val snapshot: String = "",
    val nodes: Map<String, PathwayNode> = emptyMap(),
    val resources: Map<String, PathwayResource> = emptyMap()
) {
    fun contentNode(id: String): PathwayNode.ContentNode? = nodes[id] as? PathwayNode.ContentNode
    fun contentLink(id: String): PathwayNode.ContentLink? = nodes[id] as? PathwayNode.ContentLink
    fun extensionNode(id: String): PathwayNode.ExtensionNode? = nodes[id] as? PathwayNode.ExtensionNode
    fun extensionLink(id: String): PathwayNode.ExtensionLink? = nodes[id] as? PathwayNode.ExtensionLink

    val notifications: List<PathwayResource>
        get() = resources.values.filter { it.resourceType == "notification" }

    /**
     * Canonical abbreviations list (`resourceType == "section"`, `title == "utd-abbreviation"`).
     * Picks the longest non-blank entry when a pathway carries duplicate/empty copies (e.g. 129531, 130991).
     */
    val abbreviationsResource: PathwayResource?
        get() = resources.values
            .filter { it.resourceType == "section" && it.title.equals("utd-abbreviation", ignoreCase = true) && it.content.isNotBlank() }
            .maxByOrNull { it.content.length }

    val contentExtensionCount: Int
        get() = nodes.values.count { (it as? PathwayNode.ExtensionNode)?.extension is PathwayExtension.Content }

    val orderSetCount: Int
        get() = nodes.values.count { (it as? PathwayNode.ExtensionNode)?.extension is PathwayExtension.OrderSet }

    val calculatorCount: Int
        get() = nodes.values.count { (it as? PathwayNode.ExtensionNode)?.extension is PathwayExtension.Calculator }
}

@Serializable
data class NodeLayout(
    val width: Double = 0.0,
    val height: Double = 0.0,
    val offsetNodeByX: Double = 0.0,
    val offsetNodeByY: Double = 0.0,
    val offsetChildrenByY: Double = 0.0
)

@Serializable
sealed interface PathwayNode {
    val id: String
    val title: String

    @Serializable
    data class RootNode(
        override val id: String,
        override val title: String = "",
        val contentId: String = "",
        val lastModifiedDate: String = ""
    ) : PathwayNode

    @Serializable
    data class ContentNode(
        override val id: String,
        override val title: String = "",
        val shortTitle: String = "",
        val childrenIds: List<String> = emptyList(),
        val parentIds: List<String> = emptyList(),
        val extensionIds: List<String> = emptyList(),
        val displayedResourceIds: List<String> = emptyList(),
        val resourceIds: List<String> = emptyList(),
        val questionForChildren: String = "",
        val isDefaultQuestionForChildren: Boolean = false,
        val isDefaultTitle: Boolean = false,
        val isChildrenHidden: Boolean = false,
        val isCollapsed: Boolean = false,
        val isCustomSummary: Boolean = false,
        val hideQuestionAnswersBlock: Boolean = false,
        val isSubtreeRoot: Boolean = false,
        val comment: String = "",
        val variable: String = "",
        val layout: NodeLayout = NodeLayout()
    ) : PathwayNode

    @Serializable
    data class ContentLink(
        override val id: String,
        override val title: String = "",
        val shortLabel: String = "",
        val from: String = "",
        val to: String = "",
        val autoRouteFormula: String = "",
        val isAutoRouteEnabled: Boolean = false,
        val isAutoRouteExpressionEnabled: Boolean? = null,
        val isDefaultTitle: Boolean = false,
        val resourceIds: List<String> = emptyList(),
        val variable: String = ""
    ) : PathwayNode

    @Serializable
    data class ExtensionNode(
        override val id: String,
        override val title: String = "",
        val extension: PathwayExtension
    ) : PathwayNode

    @Serializable
    data class ExtensionLink(
        override val id: String,
        override val title: String = "",
        val from: String = "",
        val to: String = "",
        val enableFormula: Boolean = false,
        val formula: String = "",
        val isBlockRender: Boolean = false,
        val isSummaryLink: Boolean = false
    ) : PathwayNode
}

@Serializable
sealed interface PathwayExtension {
    val id: String
    val title: String
    val resourceIds: List<String>

    @Serializable
    data class Content(
        override val id: String,
        override val title: String = "",
        override val resourceIds: List<String> = emptyList(),
        val content: String = "",
        val isSearchable: Boolean = true
    ) : PathwayExtension

    @Serializable
    data class OrderSet(
        override val id: String,
        override val title: String = "",
        override val resourceIds: List<String> = emptyList(),
        val nodes: List<ExtensionInnerNode> = emptyList(),
        val connections: List<ExtensionConnection> = emptyList()
    ) : PathwayExtension

    @Serializable
    data class Calculator(
        override val id: String,
        override val title: String = "",
        override val resourceIds: List<String> = emptyList(),
        val nodes: List<ExtensionInnerNode> = emptyList(),
        val connections: List<ExtensionConnection> = emptyList()
    ) : PathwayExtension
}

@Serializable
data class NodePosition(
    val x: Double = 0.0,
    val y: Double = 0.0
)

@Serializable
data class ExtensionConnection(
    val id: String = "",
    val source: String,
    val target: String
) {
    val sourceNodeId: String get() = source.substringBefore(':')
    val sourcePortIndex: Int get() = source.substringAfterLast(':', "0").toIntOrNull() ?: 0
    val targetNodeId: String get() = target.substringBefore(':')
}

@Serializable
data class ChoiceOption(
    val id: String = "",
    val title: String = "",
    val variable: String = "",
    val selectedValue: String = "",
    val notSelectedValue: String = "",
    val isDisabled: Boolean = false,
    val disableReason: String = "",
    val isNoneOfAbove: Boolean = false,
    val includeInSummary: Boolean = false,
    val orderSummary: String = "",
    val decisionSummary: String = "",
    val category: String? = null
)

@Serializable
data class DecisionOption(
    val id: String = "",
    val label: String = "",
    val value: String = "",
    val isUnitMode: Boolean = false
)

@Serializable
data class MatrixRowOption(
    val id: String = "",
    val title: String = "",
    val rightTitle: String = "",
    val variable: String = ""
)

@Serializable
data class MatrixResponseOption(
    val title: String = "",
    val value: String = ""
)

@Serializable
sealed interface ExtensionInnerNode {
    val id: String
    val position: NodePosition

    @Serializable
    data class Start(
        override val id: String,
        override val position: NodePosition = NodePosition(),
        val description: String = ""
    ) : ExtensionInnerNode

    @Serializable
    data class Endpoint(
        override val id: String,
        override val position: NodePosition = NodePosition(),
        val description: String = "",
        val summary: String = "",
        val summarySkipped: String = "",
        val summaryUncompleted: String = "",
        val decisionSummaryCompleted: String = "",
        val decisionSummarySkipped: String = "",
        val useCalculatorSummaries: Boolean = false,
        val useSkippedSummaryAsDecisionSummary: Boolean = false
    ) : ExtensionInnerNode

    @Serializable
    data class Info(
        override val id: String,
        override val position: NodePosition = NodePosition(),
        val title: String = "",
        val label: String = "",
        val name: String = "",
        val text: String = "",
        val description: String = "",
        val indent: Int = 0,
        val viewWidth: String = ""
    ) : ExtensionInnerNode

    @Serializable
    data class TextValue(
        override val id: String,
        override val position: NodePosition = NodePosition(),
        val title: String = "",
        val label: String = "",
        val name: String = "",
        val text: String = "",
        val description: String = "",
        val value: String = "",
        val variable: String = ""
    ) : ExtensionInnerNode

    @Serializable
    data class TextInput(
        override val id: String,
        override val position: NodePosition = NodePosition(),
        val title: String = "",
        val text: String = "",
        val description: String = "",
        val placeholder: String = "",
        val required: Boolean = false,
        val variable: String = "",
        val blockRender: Boolean = false
    ) : ExtensionInnerNode

    @Serializable
    data class NumberInput(
        override val id: String,
        override val position: NodePosition = NodePosition(),
        val title: String = "",
        val label: String = "",
        val name: String = "",
        val text: String = "",
        val description: String = "",
        val hint: String = "",
        val placeholder: String = "",
        val required: Boolean = false,
        val variable: String = "",
        val isNumericalType: Boolean = true,
        val defaultUnit: String = "",
        val minRangeValue: Double? = null,
        val maxRangeValue: Double? = null,
        val format: String = "",
        val blockRender: Boolean = false
    ) : ExtensionInnerNode {
        val displayUnit: String
            get() = defaultUnit.trim().takeIf { it.isNotEmpty() && !it.equals("number", ignoreCase = true) }.orEmpty()
    }

    @Serializable
    data class Radio(
        override val id: String,
        override val position: NodePosition = NodePosition(),
        val title: String = "",
        val label: String = "",
        val name: String = "",
        val text: String = "",
        val description: String = "",
        val variable: String = "",
        val required: Boolean = false,
        val alignment: String = "",
        val style: String = "",
        val category: String? = null,
        val includeInSummary: Boolean = false,
        val indent: Int = 0,
        val viewWidth: String = "",
        val blockRender: Boolean = false,
        val orderSummary: String = "",
        val decisionSummary: String = "",
        val options: List<ChoiceOption> = emptyList()
    ) : ExtensionInnerNode

    @Serializable
    data class Multi(
        override val id: String,
        override val position: NodePosition = NodePosition(),
        val title: String = "",
        val label: String = "",
        val name: String = "",
        val text: String = "",
        val description: String = "",
        val variable: String = "",
        val required: Boolean = false,
        val category: String? = null,
        val includeInSummary: Boolean = false,
        val indent: Int = 0,
        val viewWidth: String = "",
        val blockRender: Boolean = false,
        val orderSummary: String = "",
        val decisionSummary: String = "",
        val options: List<ChoiceOption> = emptyList()
    ) : ExtensionInnerNode

    @Serializable
    data class Decision(
        override val id: String,
        override val position: NodePosition = NodePosition(),
        val title: String = "",
        val name: String = "",
        val text: String = "",
        val description: String = "",
        val isAdvancedMode: Boolean = false,
        val blockRender: Boolean = false,
        val options: List<DecisionOption> = emptyList()
    ) : ExtensionInnerNode

    @Serializable
    data class IfBranch(
        override val id: String,
        override val position: NodePosition = NodePosition(),
        val title: String = "",
        val label: String = "",
        val name: String = "",
        val text: String = "",
        val description: String = "",
        val expression: String = "",
        val isUnitMode: Boolean = false,
        val blockRender: Boolean = false
    ) : ExtensionInnerNode

    @Serializable
    data class FunctionNode(
        override val id: String,
        override val position: NodePosition = NodePosition(),
        val title: String = "",
        val name: String = "",
        val text: String = "",
        val description: String = "",
        val expression: String = "",
        val format: String = "",
        val defaultUnit: String = "",
        val isUnitMode: Boolean = false
    ) : ExtensionInnerNode

    @Serializable
    data class RatingScale(
        override val id: String,
        override val position: NodePosition = NodePosition(),
        val title: String = "",
        val name: String = "",
        val text: String = "",
        val description: String = "",
        val variable: String = "",
        val blockRender: Boolean = false,
        val options: List<MatrixRowOption> = emptyList(),
        val responses: List<MatrixResponseOption> = emptyList()
    ) : ExtensionInnerNode

    @Serializable
    data class TableSelect(
        override val id: String,
        override val position: NodePosition = NodePosition(),
        val title: String = "",
        val label: String = "",
        val description: String = "",
        val variable: String = "",
        val blockRender: Boolean = false,
        val options: List<MatrixRowOption> = emptyList(),
        val responses: List<MatrixResponseOption> = emptyList()
    ) : ExtensionInnerNode
}

@Serializable
data class PathwayResource(
    val id: String = "",
    val resourceId: String = "",
    val resourceType: String = "",
    val title: String = "",
    val text: String = "",
    val content: String = "",
    val url: String = "",
    val contentId: String? = null,
    val headingReferenceId: String? = null,
    val displayMode: String? = null,
    val displayTag: String? = null,
    val sectionType: String? = null,
    val notificationType: String? = null,
    val status: String? = null,
    val active: Boolean = true,
    val createdDate: String = "",
    val lastModifiedDate: String = "",
    val expirationDate: String = "",
    val resourceIds: List<String> = emptyList(),
    val supportLinks: List<String> = emptyList(),
    val originalDescription: String = "",
    val isOriginalDescription: Boolean = false,
    val hasSupportLinks: Boolean = false
)

@Serializable
sealed interface PathwayLinkTarget {
    val label: String

    @Serializable
    data class NativeTopic(
        val topicId: String,
        val sectionId: String? = null,
        override val label: String = ""
    ) : PathwayLinkTarget

    @Serializable
    data class NativeGraphic(
        val graphicId: String,
        override val label: String = ""
    ) : PathwayLinkTarget

    @Serializable
    data class NativePathway(
        val pathwayId: String,
        override val label: String = ""
    ) : PathwayLinkTarget

    @Serializable
    data class InfoPopup(
        val resourceId: String,
        val title: String,
        val htmlContent: String,
        override val label: String = ""
    ) : PathwayLinkTarget

    @Serializable
    data class Unavailable(
        val resourceRef: String,
        val reason: String,
        override val label: String = ""
    ) : PathwayLinkTarget

    @Serializable
    data class BlockedExternal(
        val url: String,
        override val label: String = ""
    ) : PathwayLinkTarget
}

@Serializable
sealed interface PathwayValue {
    fun asNumberOrNull(): Double?
    fun asBoolean(): Boolean
    fun asDisplayString(): String

    @Serializable
    data class NumberValue(
        val value: Double,
        val formatted: String? = null
    ) : PathwayValue {
        override fun asNumberOrNull(): Double? = if (value.isNaN()) null else value
        override fun asBoolean(): Boolean = value != 0.0 && !value.isNaN()
        override fun asDisplayString(): String = formatted ?: formatPathwayNumber(value)
    }

    @Serializable
    data class StringValue(val value: String) : PathwayValue {
        override fun asNumberOrNull(): Double? = value.trim().toDoubleOrNull()
        override fun asBoolean(): Boolean {
            val trimmed = value.trim()
            if (trimmed.isEmpty() || trimmed.equals("false", ignoreCase = true)) return false
            val num = trimmed.toDoubleOrNull()
            if (num != null) return num != 0.0 && !num.isNaN()
            return true
        }
        override fun asDisplayString(): String = value
    }

    @Serializable
    data class BooleanValue(val value: Boolean) : PathwayValue {
        override fun asNumberOrNull(): Double = if (value) 1.0 else 0.0
        override fun asBoolean(): Boolean = value
        override fun asDisplayString(): String = if (value) "true" else "false"
    }

    companion object {
        fun fromRaw(raw: String): PathwayValue {
            val trimmed = raw.trim()
            val num = trimmed.toDoubleOrNull()
            return when {
                num != null && num.isFinite() -> NumberValue(num)
                trimmed.equals("true", ignoreCase = true) -> BooleanValue(true)
                trimmed.equals("false", ignoreCase = true) -> BooleanValue(false)
                else -> StringValue(raw)
            }
        }
    }
}

fun normalizePathwayId(raw: String): String =
    raw.trim().removeSuffix(".html").substringAfterLast('/')

fun roundHalfAwayFromZero(value: Double, decimals: Int = 0): Double {
    if (!value.isFinite()) return value
    val d = decimals.coerceIn(0, 10)
    val factor = 10.0.pow(d.toDouble())
    val scaled = abs(value) * factor
    if (!scaled.isFinite()) return value
    val roundedAbs = floor(scaled + 0.5 + 1e-12) / factor
    val result = if (value < 0.0) -roundedAbs else roundedAbs
    return if (result == 0.0) 0.0 else result
}

fun formatPathwayNumber(value: Double): String {
    if (!value.isFinite()) return value.toString()
    val normalized = if (value == 0.0) 0.0 else value
    val roundedInt = roundHalfAwayFromZero(normalized, 0)
    if (abs(normalized - roundedInt) < 1e-9 && abs(roundedInt) < 1e15) {
        return roundedInt.toLong().toString()
    }
    val rounded = roundHalfAwayFromZero(normalized, 6)
    val s = rounded.toString()
    return if (s.contains('.') && s.endsWith('0')) {
        s.trimEnd('0').trimEnd('.')
    } else {
        s
    }
}

fun formatFixedDecimals(value: Double, decimals: Int): String {
    if (!value.isFinite()) return value.toString()
    val d = decimals.coerceIn(0, 10)
    val factor = 10.0.pow(d.toDouble())
    val scaledAbs = floor(abs(value) * factor + 0.5 + 1e-12)
    if (!scaledAbs.isFinite() || scaledAbs >= 9e18) {
        return value.toString()
    }
    val sign = if (value < 0.0 && scaledAbs > 0.0) "-" else ""
    val absLong = scaledAbs.toLong()
    if (d == 0) return "$sign$absLong"
    val factorLong = factor.toLong()
    val intPart = absLong / factorLong
    val fracPart = (absLong % factorLong).toString().padStart(d, '0')
    return "$sign$intPart.$fracPart"
}

@Serializable
data class PathwayLinkReference(
    val href: String = "",
    val resourceId: String? = null,
    val label: String = "",
    val isPopup: Boolean = false
)
