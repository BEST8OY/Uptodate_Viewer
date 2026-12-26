package com.clinref.app.ui.chat.components

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import com.clinref.app.ui.icons.ClinRefIcons
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.clinref.app.domain.ai.StreamingManager
import com.clinref.app.domain.ai.TopicRef
import com.clinref.app.ui.adaptive.AdaptiveTokens
import com.clinref.app.ui.adaptive.LocalWindowAdaptiveInfo
import com.clinref.app.ui.chat.MessageUiModel
import com.clinref.app.ui.common.nonBouncyExitSpring

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalFoundationApi::class)
@Composable
fun ChatMessageItem(
    message: MessageUiModel,
    isStreaming: Boolean = false,
    streamingState: StreamingManager.StreamingUiState? = null,
    isTurnSuccessful: Boolean = true,
    onSourceClick: ((TopicRef) -> Unit)? = null,
    onCopyMessage: (String) -> Unit = {},
    onEditMessage: ((MessageUiModel) -> Unit)? = null,
    onRetryTurn: ((String) -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val isUser = message.role == "user"
    val isCancelled = message.role == "cancelled"
    val adaptiveInfo = LocalWindowAdaptiveInfo.current

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = adaptiveInfo.horizontalMargin, vertical = 10.dp),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
    ) {
        if (isUser) {
            UserMessageBubble(
                message = message,
                isTurnSuccessful = isTurnSuccessful,
                onCopyMessage = onCopyMessage,
                onEditMessage = onEditMessage,
                onRetryTurn = onRetryTurn
            )
        } else {
            Column(
                modifier = Modifier.fillMaxWidth()
            ) {
                if (isStreaming && streamingState != null) {
                    ChatCardOrchestrationHeader(
                        streamingState = streamingState,
                        onSourceClick = { ref -> onSourceClick?.invoke(ref) }
                    )
                }

                when {
                    message.isError && !isCancelled -> {
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = MaterialTheme.colorScheme.errorContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(14.dp)
                            ) {
                                Icon(
                                    imageVector = ClinRefIcons.Filled.Error,
                                    contentDescription = "Clinical error",
                                    tint = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                SelectionContainer(modifier = Modifier.weight(1f)) {
                                    val errorTextDirection = remember(message.content) {
                                        detectStrongTextDirection(message.content).toComposeTextDirection()
                                    }
                                    Text(
                                        text = message.content,
                                        style = MaterialTheme.typography.bodyMedium.copy(textDirection = errorTextDirection),
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                }
                            }
                        }
                    }

                    isCancelled -> {
                        SelectionContainer {
                            val cancelledTextDirection = remember(message.content) {
                                detectStrongTextDirection(message.content).toComposeTextDirection()
                            }
                            Text(
                                text = message.content,
                                style = MaterialTheme.typography.bodyMedium.copy(textDirection = cancelledTextDirection),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    message.content.isNotBlank() -> {
                        if (isStreaming) {
                            // Omit SelectionContainer while streaming to avoid selection-registrar churn
                            // on every token update. Selection activates immediately upon completion.
                            ClinRefMarkdownContent(
                                content = message.content,
                                isStreaming = true
                            )
                        } else {
                            SelectionContainer {
                                ClinRefMarkdownContent(
                                    content = message.content,
                                    isStreaming = false
                                )
                            }
                        }
                    }
                }

                if (!message.isError && !isCancelled && !isStreaming && message.content.isNotBlank()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        IconButton(
                            onClick = { onCopyMessage(message.content) },
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .pointerHoverIcon(PointerIcon.Hand)
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.surfaceContainerLow,
                                modifier = Modifier.size(32.dp)
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier.fillMaxSize()
                                ) {
                                    Icon(
                                        imageVector = ClinRefIcons.Filled.ContentCopy,
                                        contentDescription = "Copy message content",
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalFoundationApi::class)
@Composable
private fun UserMessageBubble(
    message: MessageUiModel,
    isTurnSuccessful: Boolean,
    onCopyMessage: (String) -> Unit,
    onEditMessage: ((MessageUiModel) -> Unit)?,
    onRetryTurn: ((String) -> Unit)?
) {
    val bubbleColor = MaterialTheme.colorScheme.surfaceContainerHighest
    val bubbleTextColor = MaterialTheme.colorScheme.onSurface
    val adaptiveInfo = LocalWindowAdaptiveInfo.current
    val startPadding = if (adaptiveInfo.isCompact) 48.dp else 72.dp

    var isExpanded by remember(message.id) { mutableStateOf(false) }
    var hasOverflow by remember(message.id) { mutableStateOf(false) }
    var showContextMenu by remember(message.id) { mutableStateOf(false) }

    Box(modifier = Modifier.padding(start = startPadding)) {
        Surface(
            shape = MaterialTheme.shapes.large,
            color = bubbleColor,
            modifier = Modifier
                .widthIn(min = 48.dp, max = AdaptiveTokens.MaxSheetCompactWidth)
                .animateContentSize(
                    animationSpec = nonBouncyExitSpring()
                )
                .clip(MaterialTheme.shapes.large)
                .then(
                    if (hasOverflow || isExpanded) Modifier.pointerHoverIcon(PointerIcon.Hand)
                    else Modifier
                )
                .combinedClickable(
                    onClick = {
                        if (hasOverflow || isExpanded) {
                            isExpanded = !isExpanded
                        }
                    },
                    onLongClick = { showContextMenu = true }
                )
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 14.dp)
            ) {
                val messageTextDirection = remember(message.content) {
                    detectStrongTextDirection(message.content).toComposeTextDirection()
                }
                Text(
                    text = message.content,
                    style = MaterialTheme.typography.bodyLarge.copy(textDirection = messageTextDirection),
                    color = bubbleTextColor,
                    maxLines = if (isExpanded) Int.MAX_VALUE else 5,
                    overflow = TextOverflow.Ellipsis,
                    onTextLayout = { result ->
                        if (!isExpanded) {
                            hasOverflow = result.hasVisualOverflow || result.lineCount > 5
                        }
                    }
                )

                if (hasOverflow || isExpanded) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(top = 6.dp)
                    ) {
                        Text(
                            text = if (isExpanded) "Show less" else "Show more",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                            color = bubbleTextColor.copy(alpha = 0.85f)
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Icon(
                            imageVector = if (isExpanded) ClinRefIcons.Filled.KeyboardArrowUp else ClinRefIcons.Filled.KeyboardArrowDown,
                            contentDescription = null,
                            tint = bubbleTextColor.copy(alpha = 0.85f),
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }

        val itemCount = if (!isTurnSuccessful) 3 else 2
        DropdownMenuPopup(
            expanded = showContextMenu,
            onDismissRequest = { showContextMenu = false }
        ) {
            DropdownMenuGroup(
                shapes = MenuDefaults.groupShape(0, 1),
                containerColor = MenuDefaults.groupStandardContainerColor
            ) {
                DropdownMenuItem(
                    onClick = {
                        showContextMenu = false
                        onCopyMessage(message.content)
                    },
                    text = { Text("Copy", style = MaterialTheme.typography.bodyMedium) },
                    shape = MenuDefaults.leadingItemShape,
                    leadingIcon = {
                        Icon(
                            imageVector = ClinRefIcons.Filled.ContentCopy,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                )
                DropdownMenuItem(
                    onClick = {
                        showContextMenu = false
                        onEditMessage?.invoke(message)
                    },
                    text = { Text("Edit", style = MaterialTheme.typography.bodyMedium) },
                    shape = if (itemCount == 2) MenuDefaults.trailingItemShape else MenuDefaults.middleItemShape,
                    leadingIcon = {
                        Icon(
                            imageVector = ClinRefIcons.Filled.Edit,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                )
                if (!isTurnSuccessful) {
                    DropdownMenuItem(
                        onClick = {
                            showContextMenu = false
                            onRetryTurn?.invoke(message.id)
                        },
                        text = { Text("Retry", style = MaterialTheme.typography.bodyMedium) },
                        shape = MenuDefaults.trailingItemShape,
                        leadingIcon = {
                            Icon(
                                imageVector = ClinRefIcons.Filled.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    )
                }
            }
        }
    }
}
