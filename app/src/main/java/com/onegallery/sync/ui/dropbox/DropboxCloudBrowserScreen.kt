package com.onegallery.sync.ui.dropbox

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.CreateNewFolder
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.onegallery.sync.data.dropbox.DropboxBrowseEntry
import com.onegallery.sync.data.dropbox.DropboxFolderPreferences
import com.onegallery.sync.data.dropbox.DropboxRepository
import com.onegallery.sync.sync.SyncPolicy
import com.onegallery.sync.ui.theme.ZeroScaffoldContentInsets
import kotlinx.coroutines.launch

private data class DropboxCrumb(val path: String, val name: String)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DropboxCloudBrowserScreen(
    dropboxRepository: DropboxRepository,
    onFolderSelected: (path: String, label: String) -> Unit,
    onNeedSignIn: () -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val crumbs = remember { mutableStateListOf(DropboxCrumb("", "Dropbox")) }
    var folders by remember { mutableStateOf<List<DropboxBrowseEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var creating by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf(SyncPolicy.ONEDRIVE_MIRROR_ROOT) }
    var loadGeneration by remember { mutableIntStateOf(0) }
    val current = crumbs.last()

    fun reload() {
        val path = current.path
        val generation = loadGeneration + 1
        loadGeneration = generation
        scope.launch {
            loading = true
            error = null
            dropboxRepository.listFolders(path)
                .onSuccess { listed ->
                    if (generation == loadGeneration) folders = listed
                }
                .onFailure { failure ->
                    if (generation == loadGeneration) {
                        val message = failure.message ?: "Não foi possível abrir esta pasta."
                        error = message
                        if (message.contains("Entre no Dropbox", ignoreCase = true)) {
                            onNeedSignIn()
                        }
                    }
                }
            if (generation == loadGeneration) loading = false
        }
    }

    fun createFolder() {
        val parentPath = current.path
        val folderName = newFolderName
        showCreateDialog = false
        creating = true
        error = null
        scope.launch {
            dropboxRepository.createFolder(parentPath, folderName)
                .onSuccess { created ->
                    crumbs.add(DropboxCrumb(created.path, created.name))
                }
                .onFailure { failure ->
                    error = dropboxRepository.folderErrorMessage(failure)
                }
            creating = false
        }
    }

    LaunchedEffect(current.path) { reload() }

    if (showCreateDialog) {
        AlertDialog(
            onDismissRequest = { showCreateDialog = false },
            title = { Text("Criar pasta") },
            text = {
                OutlinedTextField(
                    value = newFolderName,
                    onValueChange = { newFolderName = it },
                    singleLine = true,
                    label = { Text("Nome da pasta") },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = { createFolder() },
                    enabled = newFolderName.isNotBlank() && !creating,
                ) {
                    Text("Criar")
                }
            },
            dismissButton = {
                TextButton(onClick = { showCreateDialog = false }) {
                    Text("Cancelar")
                }
            },
        )
    }

    Scaffold(
        contentWindowInsets = ZeroScaffoldContentInsets,
        topBar = {
            TopAppBar(
                title = { Text(current.name) },
                navigationIcon = {
                    IconButton(
                        onClick = {
                            if (crumbs.size > 1) crumbs.removeAt(crumbs.lastIndex) else onBack()
                        },
                    ) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Voltar")
                    }
                },
                actions = {
                    IconButton(
                        enabled = !creating,
                        onClick = {
                            newFolderName = SyncPolicy.ONEDRIVE_MIRROR_ROOT
                            showCreateDialog = true
                        },
                    ) {
                        Icon(Icons.Outlined.CreateNewFolder, contentDescription = "Criar pasta")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            Text(
                "Abra uma pasta ou crie uma nova. Depois toque em Usar esta pasta.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            Button(
                onClick = {
                    val path = DropboxFolderPreferences.normalize(current.path)
                    val label = if (path.isEmpty()) "Dropbox" else current.name
                    onFolderSelected(path, label)
                },
                enabled = !creating,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            ) {
                Text(if (current.path.isEmpty()) "Usar a pasta principal" else "Usar esta pasta")
            }
            OutlinedButton(
                onClick = {
                    newFolderName = SyncPolicy.ONEDRIVE_MIRROR_ROOT
                    showCreateDialog = true
                },
                enabled = !creating,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Text(if (creating) "Criando pasta…" else "Criar pasta")
            }
            if (loading || creating) {
                CircularProgressIndicator(modifier = Modifier.padding(16.dp))
            }
            error?.let {
                Text(
                    it,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                )
            }
            LazyColumn {
                items(folders, key = { it.path }) { folder ->
                    ListItem(
                        headlineContent = { Text(folder.name) },
                        leadingContent = { Icon(Icons.Outlined.Folder, contentDescription = null) },
                        modifier = Modifier.clickable {
                            crumbs.add(DropboxCrumb(folder.path, folder.name))
                        },
                    )
                }
            }
        }
    }
}
