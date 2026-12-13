package com.jarvis.app

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {
    private val vm: JarvisViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(Modifier.fillMaxSize()) { JarvisScreen(vm) }
            }
        }
    }

    /** Fora da tela o Android corta o microfone de apps comuns, então a conversa para junto (e poupa bateria). */
    override fun onStop() {
        vm.stopConversation()
        super.onStop()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun JarvisScreen(vm: JarvisViewModel) {
    val ctx = LocalContext.current
    val window = (ctx as ComponentActivity).window
    var input by remember { mutableStateOf("") }
    var showSettings by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()

    val micPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) vm.startConversation()
    }
    fun toggleConversation() {
        if (vm.conversing || vm.mode == Mode.LOADING) {
            vm.stopConversation()
        } else if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            vm.startConversation()
        } else {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    // tela acesa durante a conversa
    DisposableEffect(vm.conversing) {
        if (vm.conversing) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    LaunchedEffect(vm.chat.size, vm.chat.lastOrNull()?.text) {
        if (vm.chat.isNotEmpty()) listState.animateScrollToItem(vm.chat.lastIndex)
    }

    val status = when (vm.mode) {
        Mode.IDLE -> ""
        Mode.LOADING -> vm.loadingText
        Mode.LISTENING -> if (vm.heard.isNotBlank()) "Você: ${vm.heard}" else "Ouvindo… pode falar"
        Mode.THINKING -> if (vm.queuedCount > 0) "Pensando… (${vm.queuedCount} fala(s) na fila)" else "Pensando…"
        Mode.SPEAKING -> buildString {
            append("Falando…")
            if (vm.heard.isNotBlank()) append(" Você: ${vm.heard}")
            if (vm.queuedCount > 0) append(" (${vm.queuedCount} fala(s) para responder depois)")
        }
    }

    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
        TopAppBar(
            title = { Text("Jarvis") },
            actions = { TextButton(onClick = { showSettings = true }) { Text("Ajustes") } }
        )
        LazyColumn(
            Modifier.weight(1f).padding(horizontal = 12.dp),
            state = listState,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(vm.chat) { m ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = if (m.fromUser) Arrangement.End else Arrangement.Start) {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = if (m.fromUser) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.widthIn(max = 300.dp)
                    ) { Text(m.text, Modifier.padding(10.dp)) }
                }
            }
        }
        if (status.isNotEmpty()) {
            Text(status, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall)
        }
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = input, onValueChange = { input = it },
                modifier = Modifier.weight(1f), placeholder = { Text("Digite…") }, maxLines = 3
            )
            Spacer(Modifier.width(6.dp))
            if (input.isNotBlank()) {
                FilledIconButton(onClick = { vm.send(input); input = "" }) { Text("➤") }
            } else {
                Button(onClick = ::toggleConversation) { Text(if (vm.conversing || vm.mode == Mode.LOADING) "⏹ Parar" else "🎙 Conversar") }
            }
        }
    }

    if (showSettings) {
        var provider by remember { mutableStateOf(vm.provider) }
        var key by remember { mutableStateOf(vm.keyFor(vm.provider)) }
        var model by remember { mutableStateOf(vm.modelFor(vm.provider)) }
        AlertDialog(
            onDismissRequest = { showSettings = false },
            title = { Text("Ajustes") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Dropdown("Provedor de IA", provider.label, Provider.values().map { it.label }) { sel ->
                        provider = Provider.values().first { it.label == sel }
                        key = vm.keyFor(provider)
                        model = vm.modelFor(provider)
                    }
                    OutlinedTextField(
                        key, { key = it }, label = { Text("Chave de API · ${provider.label}") }, singleLine = true
                    )
                    Dropdown("Modelo", model, vm.modelsFor(provider)) { model = it }
                    TextButton(
                        onClick = { vm.refreshModels(provider, key) },
                        enabled = key.isNotBlank() && !vm.loadingModels
                    ) { Text("Atualizar lista de modelos") }
                    if (vm.modelsStatus.isNotEmpty()) Text(vm.modelsStatus, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                TextButton(onClick = { vm.saveSettings(provider, key, model); showSettings = false }) { Text("Salvar") }
            },
            dismissButton = { TextButton(onClick = { showSettings = false }) { Text("Cancelar") } }
        )
    }
}

/** Lista de seleção (sem digitar). */
@Composable
private fun Dropdown(label: String, value: String, options: List<String>, onSelect: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column {
        Text(label, style = MaterialTheme.typography.labelSmall)
        Box {
            OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) { Text(value, maxLines = 1) }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                options.forEach { opt ->
                    DropdownMenuItem(text = { Text(opt) }, onClick = { open = false; onSelect(opt) })
                }
            }
        }
    }
}
