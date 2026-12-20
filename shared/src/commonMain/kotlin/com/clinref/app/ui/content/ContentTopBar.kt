package com.clinref.app.ui.content

import com.clinref.app.ui.icons.ClinRefIcons
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ContentTopBar(
    title: String,
    onBackClick: () -> Unit,
    isModal: Boolean = false,
    modifier: Modifier = Modifier
) {
    TopAppBar(
        title = {
            Text(
                text = title.ifEmpty { "Content" },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        },
        navigationIcon = {
            IconButton(onClick = onBackClick) {
                if (isModal) {
                    Icon(
                        imageVector = ClinRefIcons.Filled.Close,
                        contentDescription = "Close article"
                    )
                } else {
                    Icon(
                        imageVector = ClinRefIcons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back"
                    )
                }
            }
        },
        modifier = modifier
    )
}

