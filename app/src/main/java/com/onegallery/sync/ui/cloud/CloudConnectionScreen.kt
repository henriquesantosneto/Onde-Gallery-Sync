package com.onegallery.sync.ui.cloud

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.PhoneAndroid
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.onegallery.sync.sync.SyncMode
import com.onegallery.sync.ui.theme.ZeroScaffoldContentInsets

/** Um caminho só: escolher a nuvem, ou ficar só com a galeria do aparelho. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CloudConnectionScreen(
    currentMode: SyncMode,
    onOneDrive: () -> Unit,
    onDropbox: () -> Unit,
    onLocalOnly: () -> Unit,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    Scaffold(
        contentWindowInsets = ZeroScaffoldContentInsets,
        topBar = {
            TopAppBar(
                title = { Text("Nuvem") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Voltar")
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
                "Escolha onde a galeria sincroniza. Dá para trocar depois em Ajustes.",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
            )
            ListItem(
                headlineContent = { Text("OneDrive") },
                supportingContent = {
                    Text(
                        if (currentMode == SyncMode.ONEDRIVE_GRAPH) {
                            "Em uso · conta Microsoft e pasta na nuvem"
                        } else {
                            "Conta Microsoft e pasta na nuvem"
                        },
                    )
                },
                leadingContent = { Icon(Icons.Outlined.Cloud, contentDescription = null) },
                modifier = Modifier.clickable(onClick = onOneDrive),
            )
            ListItem(
                headlineContent = { Text("Dropbox") },
                supportingContent = {
                    Text(
                        if (currentMode == SyncMode.DROPBOX) {
                            "Em uso · conta Dropbox e pasta na nuvem"
                        } else {
                            "Conta Dropbox e pasta na nuvem"
                        },
                    )
                },
                leadingContent = { Icon(Icons.Outlined.Cloud, contentDescription = null) },
                modifier = Modifier.clickable(onClick = onDropbox),
            )
            ListItem(
                headlineContent = { Text("Só galeria local") },
                supportingContent = {
                    Text(
                        if (currentMode == SyncMode.LOCAL_ONLY) {
                            "Em uso · sem sincronizar com a nuvem"
                        } else {
                            "Sem sincronizar com a nuvem"
                        },
                    )
                },
                leadingContent = { Icon(Icons.Outlined.PhoneAndroid, contentDescription = null) },
                modifier = Modifier.clickable(onClick = onLocalOnly),
            )
        }
    }
}
