package com.onegallery.sync.ui.debug

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.onegallery.sync.debug.DebugCrashLog
import com.onegallery.sync.ui.theme.ZeroScaffoldContentInsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DebugCrashHistoryScreen(
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    var entries by remember { mutableStateOf(DebugCrashLog.history(context)) }
    var openId by remember { mutableStateOf<String?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    val openReport = openId?.let { DebugCrashLog.readHistory(context, it) }

    if (openReport != null && openId != null) {
        val id = openId.orEmpty()
        DebugCrashScreen(
            report = openReport,
            title = "Erro ao fechar",
            continueLabel = "Voltar",
            explanation = "Este texto ficou salvo. Pode copiar, voltar para a lista ou apagar.",
            onContinue = { openId = null },
            onDelete = {
                DebugCrashLog.deleteHistory(context, id)
                entries = DebugCrashLog.history(context)
                openId = null
            },
        )
        return
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Apagar o histórico?") },
            text = { Text("Os erros salvos somem. Um fechamento novo volta a ser gravado.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        DebugCrashLog.clearHistory(context)
                        entries = emptyList()
                        confirmClear = false
                    },
                ) {
                    Text("Apagar")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) {
                    Text("Cancelar")
                }
            },
        )
    }

    Scaffold(
        contentWindowInsets = ZeroScaffoldContentInsets,
        topBar = {
            TopAppBar(
                title = { Text("Erros ao fechar") },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Voltar")
                    }
                },
                actions = {
                    if (entries.isNotEmpty()) {
                        TextButton(onClick = { confirmClear = true }) {
                            Text("Apagar tudo")
                        }
                    }
                },
            )
        },
    ) { padding ->
        if (entries.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Nenhum erro gravado.", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Se o app fechar sozinho, o texto aparece aqui e também na próxima abertura. " +
                        "Queda nativa de vídeo ou memória pode fechar sem deixar texto.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return@Scaffold
        }
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(bottom = 24.dp),
        ) {
            items(entries, key = { it.id }) { entry ->
                ListItem(
                    headlineContent = { Text(entry.summary) },
                    supportingContent = { Text(formatWhen(entry.whenEpochMs)) },
                    trailingContent = {
                        TextButton(
                            onClick = {
                                DebugCrashLog.deleteHistory(context, entry.id)
                                entries = DebugCrashLog.history(context)
                            },
                        ) {
                            Text("Apagar")
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { openId = entry.id },
                )
                HorizontalDivider()
            }
        }
    }
}

private fun formatWhen(epochMs: Long): String {
    val format = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale("pt", "BR"))
    return format.format(Date(epochMs))
}
