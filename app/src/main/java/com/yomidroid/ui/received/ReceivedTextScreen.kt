package com.yomidroid.ui.received

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yomidroid.data.AppDatabase
import com.yomidroid.data.ReceivedTextEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Log of every text other apps sent in (Hookerino lines, share sheet, PROCESS_TEXT).
 * Tapping an entry re-opens it in Now → Parse.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReceivedTextScreen(
    onBack: () -> Unit,
    onOpen: (text: String, speaker: String?) -> Unit
) {
    val context = LocalContext.current
    val dao = remember { AppDatabase.getInstance(context).receivedTextDao() }
    val entries by dao.observeAll().collectAsState(initial = null)
    val scope = rememberCoroutineScope()
    var confirmClear by remember { mutableStateOf(false) }
    // Filter by game/source. null = all; NO_SOURCE = entries without a source.
    var sourceFilter by remember { mutableStateOf<String?>(null) }

    androidx.activity.compose.BackHandler(onBack = onBack)

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Received texts") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    if (!entries.isNullOrEmpty()) {
                        IconButton(onClick = { confirmClear = true }) {
                            Icon(Icons.Default.DeleteSweep, contentDescription = "Clear all")
                        }
                    }
                }
            )
        }
    ) { padding ->
        val list = entries
        when {
            list == null -> Box(Modifier.fillMaxSize().padding(padding))
            list.isEmpty() -> Box(
                modifier = Modifier.fillMaxSize().padding(padding).padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Nothing received yet.\nText sent from Hookerino, the share sheet or the text-selection menu shows up here.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center
                )
            }
            else -> {
              // Sources, most recently active first.
              val sources = remember(list) { list.map { it.source ?: NO_SOURCE }.distinct() }
              val shown = remember(list, sourceFilter) {
                  if (sourceFilter == null) list else list.filter { (it.source ?: NO_SOURCE) == sourceFilter }
              }
              LazyColumn(
                modifier = Modifier.fillMaxSize().padding(padding),
                contentPadding = PaddingValues(vertical = 8.dp)
            ) {
                if (sources.size > 1) {
                    item {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            item {
                                FilterChip(
                                    selected = sourceFilter == null,
                                    onClick = { sourceFilter = null },
                                    label = { Text("All") }
                                )
                            }
                            items(sources) { src ->
                                FilterChip(
                                    selected = sourceFilter == src,
                                    onClick = { sourceFilter = if (sourceFilter == src) null else src },
                                    label = { Text(if (src == NO_SOURCE) "Other" else src, maxLines = 1) }
                                )
                            }
                        }
                    }
                }
                item {
                    Text(
                        text = "${shown.size} received · tap to analyze",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                    )
                }
                items(shown, key = { it.id }) { entry ->
                    ReceivedRow(
                        entry = entry,
                        onClick = { onOpen(entry.text, entry.speaker) },
                        onDelete = { scope.launch { withContext(Dispatchers.IO) { dao.delete(entry.id) } } }
                    )
                    HorizontalDivider()
                }
            }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear received texts?") },
            text = { Text("This deletes the whole received-text log. It can't be undone.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    scope.launch { withContext(Dispatchers.IO) { dao.deleteAll() } }
                }) { Text("Clear") }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("Cancel") }
            }
        )
    }
}

private const val NO_SOURCE = "\u0000none"

private val timeFormat = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())

@Composable
private fun ReceivedRow(
    entry: ReceivedTextEntity,
    onClick: () -> Unit,
    onDelete: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            val meta = listOfNotNull(
                timeFormat.format(Date(entry.timestamp)),
                entry.source,
                entry.speaker
            ).joinToString(" · ")
            Text(
                text = meta,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = entry.text,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis
            )
        }
        IconButton(onClick = onDelete) {
            Icon(
                Icons.Default.Close,
                contentDescription = "Delete",
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
