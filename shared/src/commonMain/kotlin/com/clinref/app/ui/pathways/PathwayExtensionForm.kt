package com.clinref.app.ui.pathways

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.clinref.app.domain.pathways.ChoiceOption
import com.clinref.app.domain.pathways.EvaluatedExtensionTrace
import com.clinref.app.domain.pathways.ExtensionCompletionStatus
import com.clinref.app.domain.pathways.ExtensionInnerNode
import com.clinref.app.domain.pathways.ExtensionRunState
import com.clinref.app.domain.pathways.MatrixResponseOption
import com.clinref.app.domain.pathways.MatrixRowOption
import com.clinref.app.domain.pathways.PathwayExtension
import com.clinref.app.domain.pathways.PathwayHtmlSanitizer
import com.clinref.app.domain.pathways.PathwayLinkReference
import com.clinref.app.domain.pathways.PathwayValue
import com.clinref.app.domain.pathways.formatPathwayNumber
import com.clinref.app.ui.icons.ClinRefIcons

private const val PLACEHOLDER_DESCRIPTION = "Fill in description"
private const val PLACEHOLDER_RESPONSE = "New response"

/**
 * Generic native Compose form engine rendering all 3 extension types:
 * `content`, `orderSet`, and all 19 `calculator`s across all 13 inner node types.
 */
@Composable
fun PathwayExtensionCard(
    extension: PathwayExtension,
    titleOverride: String,
    runState: ExtensionRunState,
    trace: EvaluatedExtensionTrace,
    variables: Map<String, PathwayValue>,
    onLinkClick: (PathwayLinkReference) -> Unit,
    onSelectRadio: (String, String) -> Unit,
    onToggleMulti: (String, String) -> Unit,
    onInputChange: (String, String) -> Unit,
    onSelectMatrix: (String, String, String) -> Unit,
    onSkip: () -> Unit,
    onReset: () -> Unit,
    modifier: Modifier = Modifier
) {
    val heading = PathwayHtmlSanitizer.stripToPlainText(titleOverride.ifBlank { extension.title })
    val badge = when (extension) {
        is PathwayExtension.Calculator -> "Calculator"
        is PathwayExtension.OrderSet -> "Order Set / Checklist"
        is PathwayExtension.Content -> null
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(
            width = 1.dp,
            color = if (extension is PathwayExtension.Calculator) {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
            } else {
                MaterialTheme.colorScheme.outlineVariant
            }
        ),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (heading.isNotBlank() || badge != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (badge != null) {
                        Icon(
                            imageVector = if (extension is PathwayExtension.Calculator) {
                                ClinRefIcons.Filled.Tune
                            } else {
                                ClinRefIcons.AutoMirrored.Filled.List
                            },
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        if (badge != null) {
                            Text(
                                text = badge,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }
                        if (heading.isNotBlank()) {
                            Text(
                                text = heading,
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                    if (extension !is PathwayExtension.Content) {
                        TextButton(
                            onClick = onReset,
                            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                        ) {
                            Text("Reset")
                        }
                    }
                }
            }

            when (extension) {
                is PathwayExtension.Content -> {
                    PathwayHtmlContent(
                        html = extension.content,
                        variables = variables,
                        onLinkClick = onLinkClick
                    )
                }

                is PathwayExtension.OrderSet,
                is PathwayExtension.Calculator -> {
                    if (runState.status == ExtensionCompletionStatus.SKIPPED) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(
                                    text = "Skipped",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                if (trace.summaryHtml.isNotBlank()) {
                                    PathwayHtmlContent(
                                        html = trace.summaryHtml,
                                        variables = variables,
                                        onLinkClick = onLinkClick
                                    )
                                }
                                OutlinedButton(
                                    onClick = onReset,
                                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                                ) {
                                    Text("Re-open")
                                }
                            }
                        }
                    } else {
                        trace.visibleNodes.forEachIndexed { idx, inner ->
                            if (idx > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                            RenderInnerNode(
                                node = inner,
                                runState = runState,
                                errorText = trace.validationErrors[inner.id],
                                variables = variables,
                                onLinkClick = onLinkClick,
                                onSelectRadio = { optId -> onSelectRadio(inner.id, optId) },
                                onToggleMulti = { optId -> onToggleMulti(inner.id, optId) },
                                onInputChange = { value -> onInputChange(inner.id, value) },
                                onSelectMatrix = { rowId, respVal -> onSelectMatrix(inner.id, rowId, respVal) }
                            )
                        }

                        if (trace.summaryHtml.isNotBlank() && trace.status == ExtensionCompletionStatus.COMPLETED) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.7f),
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        text = if (extension is PathwayExtension.Calculator) "Calculated Result" else "Summary",
                                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                        color = MaterialTheme.colorScheme.onPrimaryContainer
                                    )
                                    PathwayHtmlContent(
                                        html = trace.summaryHtml,
                                        variables = variables,
                                        onLinkClick = onLinkClick,
                                        baseTextStyle = MaterialTheme.typography.bodyMedium
                                    )
                                }
                            }
                        }

                        if (trace.status != ExtensionCompletionStatus.COMPLETED) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                TextButton(
                                    onClick = onSkip,
                                    colors = ButtonDefaults.textButtonColors(
                                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                                    ),
                                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)
                                ) {
                                    Text("Skip")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RenderInnerNode(
    node: ExtensionInnerNode,
    runState: ExtensionRunState,
    errorText: String?,
    variables: Map<String, PathwayValue>,
    onLinkClick: (PathwayLinkReference) -> Unit,
    onSelectRadio: (String) -> Unit,
    onToggleMulti: (String) -> Unit,
    onInputChange: (String) -> Unit,
    onSelectMatrix: (String, String) -> Unit
) {
    when (node) {
        is ExtensionInnerNode.Info -> {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                val prompt = node.text.ifBlank { node.title }
                if (prompt.isNotBlank()) {
                    PathwayHtmlContent(html = prompt, variables = variables, onLinkClick = onLinkClick)
                }
                if (node.description.isNotBlank() && node.description != PLACEHOLDER_DESCRIPTION) {
                    PathwayHtmlContent(
                        html = node.description,
                        variables = variables,
                        onLinkClick = onLinkClick,
                        baseTextStyle = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        is ExtensionInnerNode.Radio -> {
            val selectedId = runState.radioSelections[node.id]
            ChoiceListSection(
                headerHtml = choiceHeader(node.text, node.description, node.title),
                options = node.options,
                isSelected = { it.id == selectedId },
                onOptionClick = { onSelectRadio(it.id) },
                isMulti = false,
                variables = variables,
                onLinkClick = onLinkClick
            )
        }

        is ExtensionInnerNode.Multi -> {
            val chosen = runState.multiSelections[node.id].orEmpty()
            ChoiceListSection(
                headerHtml = choiceHeader(node.text, node.description, node.title),
                options = node.options,
                isSelected = { it.id in chosen },
                onOptionClick = { onToggleMulti(it.id) },
                isMulti = true,
                variables = variables,
                onLinkClick = onLinkClick
            )
        }

        is ExtensionInnerNode.NumberInput -> {
            val focusManager = LocalFocusManager.current
            val externalVal = runState.inputValues[node.id].orEmpty()
            var localText by remember(node.id) { mutableStateOf(externalVal) }
            LaunchedEffect(externalVal) {
                if (externalVal != localText) localText = externalVal
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val prompt = node.description.takeIf { it.isNotBlank() && it != PLACEHOLDER_DESCRIPTION }
                    ?: node.text.ifBlank { node.title }
                if (prompt.isNotBlank()) {
                    PathwayHtmlContent(
                        html = prompt,
                        variables = variables,
                        onLinkClick = onLinkClick,
                        baseTextStyle = MaterialTheme.typography.bodyMedium
                    )
                }
                val supportingText = errorText ?: buildString {
                    if (node.hint.isNotBlank()) append(node.hint)
                    else if (node.minRangeValue != null || node.maxRangeValue != null) {
                        append("Range: ")
                        append(node.minRangeValue?.let { formatPathwayNumber(it) } ?: "any")
                        append(" – ")
                        append(node.maxRangeValue?.let { formatPathwayNumber(it) } ?: "any")
                    }
                }.takeIf { it.isNotBlank() }

                OutlinedTextField(
                    value = localText,
                    onValueChange = { next ->
                        localText = next
                        onInputChange(next)
                    },
                    singleLine = true,
                    isError = errorText != null,
                    shape = RoundedCornerShape(12.dp),
                    placeholder = node.placeholder.takeIf { it.isNotBlank() }?.let { { Text(it) } },
                    suffix = node.displayUnit.takeIf { it.isNotEmpty() }?.let { { Text(it) } },
                    supportingText = supportingText?.let { { Text(it) } },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = if (node.isNumericalType) KeyboardType.Decimal else KeyboardType.Text,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        is ExtensionInnerNode.TextInput -> {
            val focusManager = LocalFocusManager.current
            val externalVal = runState.inputValues[node.id].orEmpty()
            var localText by remember(node.id) { mutableStateOf(externalVal) }
            LaunchedEffect(externalVal) {
                if (externalVal != localText) localText = externalVal
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val prompt = node.text.ifBlank { node.title }
                if (prompt.isNotBlank()) {
                    PathwayHtmlContent(html = prompt, variables = variables, onLinkClick = onLinkClick)
                }
                OutlinedTextField(
                    value = localText,
                    onValueChange = { next ->
                        localText = next
                        onInputChange(next)
                    },
                    shape = RoundedCornerShape(12.dp),
                    placeholder = node.placeholder.takeIf { it.isNotBlank() }?.let { { Text(it) } },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { focusManager.clearFocus() }),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        is ExtensionInnerNode.RatingScale -> {
            MatrixSelectSection(
                titleHtml = node.title,
                descriptionHtml = node.description.takeIf { it.isNotBlank() && it != PLACEHOLDER_DESCRIPTION }.orEmpty(),
                rows = node.options,
                responses = node.responses,
                selections = runState.matrixSelections[node.id].orEmpty(),
                includeValuePrefix = true,
                variables = variables,
                onLinkClick = onLinkClick,
                onSelect = onSelectMatrix
            )
        }

        is ExtensionInnerNode.TableSelect -> {
            MatrixSelectSection(
                titleHtml = node.title.ifBlank { node.label },
                descriptionHtml = node.description.takeIf { it.isNotBlank() && it != PLACEHOLDER_DESCRIPTION }.orEmpty(),
                rows = node.options,
                responses = node.responses,
                selections = runState.matrixSelections[node.id].orEmpty(),
                includeValuePrefix = false,
                variables = variables,
                onLinkClick = onLinkClick,
                onSelect = onSelectMatrix
            )
        }

        is ExtensionInnerNode.Start,
        is ExtensionInnerNode.Endpoint,
        is ExtensionInnerNode.TextValue,
        is ExtensionInnerNode.FunctionNode,
        is ExtensionInnerNode.IfBranch,
        is ExtensionInnerNode.Decision -> {
            // Non-interactive logic nodes are evaluated automatically by PathwaySession.
        }
    }
}

private fun choiceHeader(text: String, description: String, title: String): String =
    text.ifBlank { description.takeIf { it != PLACEHOLDER_DESCRIPTION }.orEmpty() }.ifBlank { title }

@Composable
private fun ChoiceListSection(
    headerHtml: String,
    options: List<ChoiceOption>,
    isSelected: (ChoiceOption) -> Boolean,
    onOptionClick: (ChoiceOption) -> Unit,
    isMulti: Boolean,
    variables: Map<String, PathwayValue>,
    onLinkClick: (PathwayLinkReference) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (headerHtml.isNotBlank()) {
            PathwayHtmlContent(
                html = headerHtml,
                variables = variables,
                onLinkClick = onLinkClick,
                baseTextStyle = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium)
            )
        }
        options.forEach { opt ->
            val selected = isSelected(opt)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(enabled = !opt.isDisabled) { onOptionClick(opt) }
                    .pointerHoverIcon(if (opt.isDisabled) PointerIcon.Default else PointerIcon.Hand)
                    .padding(horizontal = 4.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (isMulti) {
                    Checkbox(
                        checked = selected,
                        onCheckedChange = if (opt.isDisabled) null else ({ onOptionClick(opt) }),
                        enabled = !opt.isDisabled
                    )
                } else {
                    RadioButton(
                        selected = selected,
                        onClick = if (opt.isDisabled) null else ({ onOptionClick(opt) }),
                        enabled = !opt.isDisabled
                    )
                }
                Spacer(Modifier.width(4.dp))
                Column(modifier = Modifier.weight(1f)) {
                    PathwayHtmlContent(
                        html = opt.title,
                        variables = variables,
                        onLinkClick = onLinkClick,
                        baseTextStyle = MaterialTheme.typography.bodyMedium
                    )
                    if (opt.isDisabled && opt.disableReason.isNotBlank()) {
                        Text(
                            text = PathwayHtmlSanitizer.stripToPlainText(opt.disableReason),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MatrixSelectSection(
    titleHtml: String,
    descriptionHtml: String,
    rows: List<MatrixRowOption>,
    responses: List<MatrixResponseOption>,
    selections: Map<String, String>,
    includeValuePrefix: Boolean,
    variables: Map<String, PathwayValue>,
    onLinkClick: (PathwayLinkReference) -> Unit,
    onSelect: (String, String) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (titleHtml.isNotBlank()) {
            Text(
                text = PathwayHtmlSanitizer.stripToPlainText(titleHtml),
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold)
            )
        }
        if (descriptionHtml.isNotBlank()) {
            PathwayHtmlContent(
                html = descriptionHtml,
                variables = variables,
                onLinkClick = onLinkClick,
                baseTextStyle = MaterialTheme.typography.bodySmall
            )
        }
        rows.forEach { row ->
            val chosenVal = selections[row.id]
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    PathwayHtmlContent(
                        html = row.title,
                        variables = variables,
                        onLinkClick = onLinkClick,
                        baseTextStyle = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                        modifier = Modifier.weight(1f)
                    )
                    if (row.rightTitle.isNotBlank()) {
                        Spacer(Modifier.width(8.dp))
                        PathwayHtmlContent(
                            html = row.rightTitle,
                            variables = variables,
                            onLinkClick = onLinkClick,
                            baseTextStyle = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    responses.forEach { resp ->
                        val selected = chosenVal == resp.value
                        val cleanTitle = PathwayHtmlSanitizer.stripToPlainText(resp.title)
                            .takeIf { it.isNotBlank() && it != PLACEHOLDER_RESPONSE }
                        val label = when {
                            includeValuePrefix && cleanTitle != null -> "${resp.value} · $cleanTitle"
                            cleanTitle != null -> cleanTitle
                            else -> resp.value
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (selected) MaterialTheme.colorScheme.primaryContainer
                            else MaterialTheme.colorScheme.surface,
                            border = BorderStroke(
                                1.dp,
                                if (selected) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.outlineVariant
                            ),
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onSelect(row.id, resp.value) }
                                .pointerHoverIcon(PointerIcon.Hand)
                        ) {
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer
                                else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}
