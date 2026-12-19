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
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import com.onegallery.sync.ui.theme.ZeroScaffoldContentInsets
import kotlinx.coroutines.launch

private data class DropboxCrumb(val path: String, val name: String)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DropboxCloudBrowserScreen(
    dropboxRepository: DropboxRepository,
    onFolderSelected: (path: String, label: String) -> Unit,
    onBack: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val crumbs = remember { mutableStateListOf(DropboxCrumb("", "Dropbox")) }
    var folders by remember { mutableStateOf<List<DropboxBrowseEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    val current = crumbs.last()

    fun reload() {
        scope.launch {
            loading = true
            error = null
            dropboxRepository.listFolders(current.path)
                .onSuccess { folders = it }
                .onFailure { error = it.message ?: "Não foi possível abrir esta pasta." }
            loading = false
        }
    }

    LaunchedEffect(current.path) { reload() }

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
                        onClick = {
                            scope.launch {
                                dropboxRepository.createFolder(current.path, "OneGallerySync")
                                    .onSuccess { created ->
                                        crumbs.add(DropboxCrumb(created.path, created.name))
                                    }
                                    .onFailure { error = it.message }
                            }
                        },
                    ) {
                        Icon(Icons.Outlined.CreateNewFolder, contentDescription = "Criar pasta OneGallerySync")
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
            Button(
                onClick = {
                    val path = DropboxFolderPreferences.normalize(current.path)
                    val label = if (path.isEmpty()) "Dropbox" else current.name
                    onFolderSelected(path, label)
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
            ) {
                Text("Usar esta pasta")
            }
            if (loading) {
                CircularProgressIndicator(modifier = Modifier.padding(16.dp))
            }
            error?.let { Text(it, modifier = Modifier.padding(horizontal = 16.dp)) }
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
