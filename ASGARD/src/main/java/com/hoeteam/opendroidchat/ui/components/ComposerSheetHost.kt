package com.hoeteam.opendroidchat.ui.components

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.runtime.Composable

internal enum class ComposerSheet {
    Model,
    Thinking
}

/**
 * Shared host for the two independent composer sheets.
 *
 * Keeping the actual Material 3 host in one small component makes its open,
 * close, and system-back behavior directly testable without a live ViewModel.
 * The caller owns the SheetState so existing hide-before-action flows remain intact.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ComposerSheetHost(
    activeSheet: ComposerSheet?,
    sheetState: SheetState,
    onDismissRequest: () -> Unit,
    content: @Composable ColumnScope.(ComposerSheet) -> Unit
) {
    val sheet = activeSheet ?: return

    ModalBottomSheet(
        onDismissRequest = onDismissRequest,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        contentColor = MaterialTheme.colorScheme.onSurface
    ) {
        content(sheet)
    }
}
