package br.dev.painelmac.ime

import android.graphics.BitmapFactory
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import br.dev.painelmac.R
import br.dev.painelmac.domain.ClipboardTab
import br.dev.painelmac.domain.Formatters
import br.dev.painelmac.domain.MacClipboardState
import br.dev.painelmac.domain.PanelItem
import br.dev.painelmac.domain.ThumbnailSizing
import kotlinx.coroutines.delay

/**
 * Miniatura com bounds + downsample por dimensão máxima E total de
 * pixels: proporção extrema (100000x10) não decodifica inteira.
 * OutOfMemoryError é Error, não Exception: tratado à parte.
 */
private fun decodeThumbnail(bytes: ByteArray): android.graphics.Bitmap? {
    if (bytes.isEmpty() || bytes.size > 512 * 1024) return null
    return try {
        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        val options = BitmapFactory.Options().apply {
            inSampleSize = ThumbnailSizing.sampleSize(
                bounds.outWidth, bounds.outHeight,
            )
            inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
        }
        val bitmap = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size, options,
        ) ?: return null
        if (bitmap.width > ThumbnailSizing.MAX_DIMENSION * 2 ||
            bitmap.height > ThumbnailSizing.MAX_DIMENSION * 2 ||
            bitmap.width.toLong() * bitmap.height.toLong() >
            ThumbnailSizing.MAX_PIXELS * 4L
        ) {
            bitmap.recycle()
            null
        } else {
            bitmap
        }
    } catch (error: OutOfMemoryError) {
        null
    } catch (error: Exception) {
        null
    }
}

private fun String.dropLastCodePoint(): String {
    if (isEmpty()) return this
    val lastIndex = length - 1
    return if (lastIndex > 0 && this[lastIndex].isLowSurrogate() &&
        this[lastIndex - 1].isHighSurrogate()
    ) {
        substring(0, lastIndex - 1)
    } else {
        substring(0, lastIndex)
    }
}

// ---------------------------------------------------------------------------
// Painel Compose do teclado
// ---------------------------------------------------------------------------

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun ClipboardPanel(
    viewModel: ClipboardPanelViewModel,
    onBackspace: () -> Unit,
    onSpace: () -> Unit,
    onEnter: () -> Unit,
    onSwitchKeyboard: () -> Unit,
    onImport: () -> Unit,
    onOpenApp: () -> Unit,
) {
    val state by viewModel.state.collectAsState()
    var showSearchKeyboard by rememberSaveable { mutableStateOf(false) }

    if (!state.panelEnabled) {
        // Barra mínima: só o aviso e trocar de teclado (sem rede/socket).
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .height(72.dp),
            color = MaterialTheme.colorScheme.background,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = stringResource(R.string.ime_panel_disabled),
                    style = MaterialTheme.typography.bodyLarge,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(onClick = onSwitchKeyboard) {
                    Text(stringResource(R.string.ime_key_switch))
                }
            }
        }
        return
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .height(state.panelHeightDp.dp),
        color = MaterialTheme.colorScheme.background,
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            if (state.passwordField) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.ime_password_blocked),
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            }

            if (!state.passwordField) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = state.query,
                    onValueChange = { viewModel.onQueryChange(it) },
                    placeholder = {
                        Text(stringResource(R.string.ime_search_hint))
                    },
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                OutlinedButton(
                    onClick = { showSearchKeyboard = !showSearchKeyboard },
                ) {
                    val searchKeyboardDescription =
                        stringResource(R.string.ime_key_search_keyboard)
                    Text(
                        text = "⌨",
                        modifier = Modifier.semantics {
                            contentDescription = searchKeyboardDescription
                        },
                    )
                }
                MacStateDot(state.macState)
            }

            if (showSearchKeyboard) {
                SearchKeyboard(
                    onKey = { key ->
                        viewModel.onQueryChange(state.query + key)
                    },
                    onBackspace = {
                        viewModel.onQueryChange(
                            state.query.dropLastCodePoint(),
                        )
                    },
                )
            }

            TabRow(selectedTabIndex = state.tab.ordinal) {
                Tab(
                    selected = state.tab == ClipboardTab.MAC,
                    onClick = { viewModel.selectTab(ClipboardTab.MAC) },
                    text = { Text(stringResource(R.string.ime_tab_mac)) },
                )
                Tab(
                    selected = state.tab == ClipboardTab.PHONE,
                    onClick = { viewModel.selectTab(ClipboardTab.PHONE) },
                    text = { Text(stringResource(R.string.ime_tab_phone)) },
                )
                Tab(
                    selected = state.tab == ClipboardTab.PINNED,
                    onClick = { viewModel.selectTab(ClipboardTab.PINNED) },
                    text = { Text(stringResource(R.string.ime_tab_pinned)) },
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                PanelList(
                    state = state,
                    viewModel = viewModel,
                    onOpenApp = onOpenApp,
                )
            }
            } else {
                // Campo de senha: lista e ações de leitura escondidas.
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                )
            }

            state.message?.let { message ->
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(
                                when (message) {
                                    PanelMessage.FULL_TEXT_ERROR ->
                                        R.string.ime_full_text_error
                                    PanelMessage.IMPORT_EMPTY ->
                                        R.string.ime_import_empty
                                    PanelMessage.IMPORT_DONE ->
                                        R.string.ime_import_done
                                    PanelMessage.IMPORT_IGNORED ->
                                        R.string.ime_import_ignored
                                    PanelMessage.PINNED_FULL ->
                                        R.string.ime_pinned_full
                                    PanelMessage.DELETED -> R.string.ime_deleted
                                    PanelMessage.DELETE_ERROR ->
                                        R.string.ime_delete_error
                                    PanelMessage.IMAGE_ERROR ->
                                        R.string.ime_image_error
                                    PanelMessage.IMAGE_COPIED ->
                                        R.string.ime_image_copied
                                    PanelMessage.HISTORY_UNREADABLE ->
                                        R.string.ime_history_unreadable
                                    PanelMessage.HISTORY_ERROR ->
                                        R.string.ime_history_error
                                    PanelMessage.PASTE_ERROR ->
                                        R.string.ime_paste_error
                                },
                            ),
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        TextButton(onClick = { viewModel.clearMessage() }) {
                            Text(stringResource(R.string.close))
                        }
                    }
                }
            }

            BottomBar(
                onBackspace = onBackspace,
                onSpace = onSpace,
                onEnter = onEnter,
                onSwitchKeyboard = onSwitchKeyboard,
                onImport = onImport,
                onClearAll = { viewModel.requestClearAll() },
                showReadActions = !state.passwordField,
            )
        }
    }

    if (!state.passwordField) {
        PanelDialogs(state = state, viewModel = viewModel)
    }
}

@Composable
private fun MacStateDot(macState: MacClipboardState) {
    val label = stringResource(
        when (macState) {
            MacClipboardState.READY, MacClipboardState.EMPTY ->
                R.string.conn_connected
            MacClipboardState.LOADING -> R.string.conn_connecting
            MacClipboardState.OFFLINE -> R.string.ime_mac_offline
            MacClipboardState.DISABLED -> R.string.disabled
            MacClipboardState.UNAUTHORIZED -> R.string.conn_unauthorized
            MacClipboardState.CERTIFICATE_CHANGED ->
                R.string.conn_certificate_changed
            MacClipboardState.NO_MAC -> R.string.ime_no_mac
        },
    )
    Text(
        text = "● $label",
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PanelList(
    state: ClipboardPanelState,
    viewModel: ClipboardPanelViewModel,
    onOpenApp: () -> Unit,
) {
    val items = state.visibleItems()
    val searching = state.appliedQuery.isNotBlank()

    if (state.tab == ClipboardTab.MAC) {
        when (state.macState) {
            MacClipboardState.LOADING -> {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    CircularProgressIndicator()
                }
                return
            }
            MacClipboardState.DISABLED -> {
                PanelEmptyMessage(
                    text = stringResource(R.string.ime_mac_disabled),
                )
                return
            }
            MacClipboardState.UNAUTHORIZED -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(stringResource(R.string.ime_mac_unauthorized))
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(onClick = onOpenApp) {
                        Text(stringResource(R.string.ime_open_app))
                    }
                }
                return
            }
            MacClipboardState.CERTIFICATE_CHANGED -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        stringResource(
                            R.string.ime_mac_certificate_changed,
                        ),
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(onClick = onOpenApp) {
                        Text(stringResource(R.string.ime_open_app))
                    }
                }
                return
            }
            MacClipboardState.NO_MAC -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(stringResource(R.string.ime_no_mac))
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(onClick = onOpenApp) {
                        Text(stringResource(R.string.ime_open_app))
                    }
                }
                return
            }
            MacClipboardState.OFFLINE -> {
                Column(modifier = Modifier.fillMaxSize()) {
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = stringResource(R.string.ime_mac_offline),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(8.dp),
                        )
                    }
                    ItemList(items, state, viewModel, searching)
                }
                return
            }
            MacClipboardState.READY, MacClipboardState.EMPTY -> Unit
        }
    }

    if (items.isEmpty()) {
        PanelEmptyMessage(
            text = stringResource(
                when {
                    state.historyUnreadable &&
                        state.tab != ClipboardTab.MAC ->
                        R.string.ime_history_unreadable
                    searching -> R.string.ime_search_empty
                    state.tab == ClipboardTab.MAC -> R.string.ime_mac_empty
                    state.tab == ClipboardTab.PHONE -> R.string.ime_phone_empty
                    else -> R.string.ime_pinned_empty
                },
            ),
        )
        return
    }
    ItemList(items, state, viewModel, searching)
}

@Composable
private fun PanelEmptyMessage(text: String) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ItemList(
    items: List<PanelItem>,
    state: ClipboardPanelState,
    viewModel: ClipboardPanelViewModel,
    searching: Boolean,
) {
    if (items.isEmpty()) {
        PanelEmptyMessage(
            text = stringResource(
                if (searching) R.string.ime_search_empty
                else R.string.ime_mac_empty,
            ),
        )
        return
    }
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        items(items, key = { it.key }) { item ->
            PanelItemRow(
                item = item,
                thumbnail = state.thumbnailFor(item),
                loading = state.loadingItemKey == item.key,
                onTap = { viewModel.onItemTap(item) },
                onLongPress = { viewModel.onItemLongPress(item) },
            )
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PanelItemRow(
    item: PanelItem,
    thumbnail: ByteArray?,
    loading: Boolean,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
) {
    val kindLabel = stringResource(
        when (item.kind) {
            "url" -> R.string.ime_kind_url
            "email" -> R.string.ime_kind_email
            "image" -> R.string.ime_kind_image
            else -> R.string.ime_kind_text
        },
    )
    val relative = Formatters.relativeTime(
        item.timestampMs, System.currentTimeMillis(),
    )
    val description = stringResource(
        R.string.ime_item_accessibility,
        if (item.isImage) {
            kindLabel
        } else {
            "$kindLabel: ${item.preview.take(80)}"
        },
        listOfNotNull(item.sourceApp, relative).joinToString(", "),
    )
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = onTap, onLongClick = onLongPress)
            .semantics(mergeDescendants = true) {
                contentDescription = description
            },
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (item.isImage) {
                val bitmap = remember(thumbnail) {
                    thumbnail?.let { decodeThumbnail(it) }
                }
                if (bitmap != null) {
                    Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = kindLabel,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.size(56.dp),
                    )
                } else {
                    Box(
                        modifier = Modifier.size(56.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("🖼")
                    }
                }
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = kindLabel,
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    if (item.imageWidth != null && item.imageHeight != null) {
                        Text(
                            text = stringResource(
                                R.string.ime_image_size,
                                item.imageWidth,
                                item.imageHeight,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = listOfNotNull(item.sourceApp, relative)
                            .joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                Text(
                    text = when (item.kind) {
                        "url" -> "🔗"
                        "email" -> "✉"
                        else -> "📝"
                    },
                    style = MaterialTheme.typography.titleMedium,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = item.preview,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = listOfNotNull(item.sourceApp, relative)
                            .joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (loading) {
                CircularProgressIndicator(modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun BottomBar(
    onBackspace: () -> Unit,
    onSpace: () -> Unit,
    onEnter: () -> Unit,
    onSwitchKeyboard: () -> Unit,
    onImport: () -> Unit,
    onClearAll: () -> Unit,
    showReadActions: Boolean = true,
) {
    var backspaceRepeating by remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(backspaceRepeating) {
        if (backspaceRepeating) {
            delay(400)
            while (backspaceRepeating) {
                onBackspace()
                delay(60)
            }
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RepeatButton(
            label = "⌫",
            description = stringResource(R.string.ime_key_backspace),
            onPress = {
                onBackspace()
                backspaceRepeating = true
            },
            onRelease = { backspaceRepeating = false },
            modifier = Modifier.weight(1f),
        )
        OutlinedButton(onClick = onSpace, modifier = Modifier.weight(2f)) {
            Text(stringResource(R.string.ime_key_space))
        }
        OutlinedButton(onClick = onEnter, modifier = Modifier.weight(1.2f)) {
            Text(stringResource(R.string.ime_key_enter))
        }
        if (showReadActions) {
            OutlinedButton(onClick = onImport, modifier = Modifier.weight(1.2f)) {
                Text("📥 " + stringResource(R.string.ime_import))
            }
        }
        OutlinedButton(
            onClick = onSwitchKeyboard,
            modifier = Modifier.weight(1f),
        ) {
            val switchDescription = stringResource(R.string.ime_key_switch)
            Text(
                text = "🌐",
                modifier = Modifier.semantics {
                    contentDescription = switchDescription
                },
            )
        }
        if (showReadActions) {
            TextButton(onClick = onClearAll) {
                Text(stringResource(R.string.ime_clear_all))
            }
        }
    }
}

@Composable
private fun RepeatButton(
    label: String,
    description: String,
    onPress: () -> Unit,
    onRelease: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .height(48.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = description
                role = Role.Button
            },
        shape = MaterialTheme.shapes.small,
        border = androidx.compose.foundation.BorderStroke(
            1.dp, MaterialTheme.colorScheme.outline,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures(
                        onPress = {
                            onPress()
                            try {
                                tryAwaitRelease()
                            } finally {
                                onRelease()
                            }
                        },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            Text(label)
        }
    }
}

@Composable
private fun SearchKeyboard(
    onKey: (String) -> Unit,
    onBackspace: () -> Unit,
) {
    val rows = listOf("1234567890", "qwertyuiop", "asdfghjkl", "zxcvbnm")
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        rows.forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                row.forEach { key ->
                    OutlinedButton(
                        onClick = { onKey(key.toString()) },
                        modifier = Modifier.weight(1f),
                        contentPadding = androidx.compose.foundation.layout
                            .PaddingValues(horizontal = 2.dp, vertical = 6.dp),
                    ) {
                        Text(key.toString())
                    }
                }
                if (row == rows.last()) {
                    OutlinedButton(
                        onClick = onBackspace,
                        modifier = Modifier.weight(1.4f),
                        contentPadding = androidx.compose.foundation.layout
                            .PaddingValues(horizontal = 2.dp, vertical = 6.dp),
                    ) {
                        val backspaceDescription =
                            stringResource(R.string.ime_key_backspace)
                        Text(
                            text = "⌫",
                            modifier = Modifier.semantics {
                                contentDescription = backspaceDescription
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PanelDialogs(
    state: ClipboardPanelState,
    viewModel: ClipboardPanelViewModel,
) {
    state.actionItem?.let { item ->
        val isPinned = item.fullText?.let { state.pinnedTexts.contains(it) }
            ?: state.pinnedTexts.contains(item.preview)
        AlertDialog(
            onDismissRequest = { viewModel.dismissActions() },
            title = {
                Text(
                    text = item.preview.ifBlank {
                        stringResource(R.string.ime_kind_image)
                    },
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            },
            text = {
                Column {
                    if (!item.isImage) {
                        TextButton(onClick = { viewModel.togglePin(item) }) {
                            Text(
                                stringResource(
                                    if (isPinned) R.string.ime_action_unpin
                                    else R.string.ime_action_pin,
                                ),
                            )
                        }
                        TextButton(onClick = { viewModel.viewFull(item) }) {
                            Text(stringResource(R.string.ime_action_view_full))
                        }
                    }
                    TextButton(onClick = { viewModel.deleteItem(item) }) {
                        Text(stringResource(R.string.ime_action_delete))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.dismissActions() }) {
                    Text(stringResource(R.string.close))
                }
            },
        )
    }

    state.viewFullItem?.let {
        AlertDialog(
            onDismissRequest = { viewModel.dismissViewFull() },
            title = { Text(stringResource(R.string.ime_action_view_full)) },
            text = {
                Text(
                    text = state.viewFullText
                        ?: stringResource(R.string.ime_full_text_error),
                    modifier = Modifier
                        .height(200.dp)
                        .verticalScroll(rememberScrollState()),
                )
            },
            confirmButton = {
                TextButton(onClick = { viewModel.dismissViewFull() }) {
                    Text(stringResource(R.string.close))
                }
            },
        )
    }

    state.imageActionItem?.let { item ->
        AlertDialog(
            onDismissRequest = { viewModel.dismissImageActions() },
            title = { Text(stringResource(R.string.ime_image_actions_title)) },
            text = {
                Column {
                    TextButton(onClick = { viewModel.copyImage(item) }) {
                        Text(stringResource(R.string.ime_image_copy_phone))
                    }
                    TextButton(onClick = { viewModel.shareImage(item) }) {
                        Text(stringResource(R.string.ime_image_share))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { viewModel.dismissImageActions() }) {
                    Text(stringResource(R.string.close))
                }
            },
        )
    }

    if (state.confirmClear) {
        AlertDialog(
            onDismissRequest = { viewModel.dismissClearAll() },
            title = { Text(stringResource(R.string.ime_clear_all_title)) },
            text = {
                Text(
                    stringResource(
                        when {
                            state.historyUnreadable &&
                                state.confirmClearTab != ClipboardTab.MAC ->
                                R.string.ime_clear_unreadable_message
                            state.confirmClearTab == ClipboardTab.MAC ->
                                R.string.ime_clear_all_message_mac
                            state.confirmClearTab == ClipboardTab.PINNED ->
                                R.string.ime_clear_all_message_pinned
                            else ->
                                R.string.ime_clear_all_message_phone
                        },
                    ),
                )
            },
            confirmButton = {
                Button(onClick = { viewModel.clearAll() }) {
                    Text(stringResource(R.string.delete))
                }
            },
            dismissButton = {
                TextButton(onClick = { viewModel.dismissClearAll() }) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}
