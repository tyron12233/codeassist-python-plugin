package dev.codeassist.python.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import dev.codeassist.python.language.imports.normalize
import dev.codeassist.python.project.pip.ModulePackages
import dev.codeassist.python.project.pip.PYTHON_PACKAGES
import dev.codeassist.python.project.pip.PackageRow
import dev.codeassist.python.project.pip.PythonPackagesModel
import dev.ide.plugin.ui.ScreenUiContext
import java.nio.file.Path
import java.nio.file.Paths
import kotlinx.coroutines.launch

/** The packages of a project's Python modules: what is declared, what is installed, and adding or removing. */
@Composable
internal fun PackagesScreen(ctx: ScreenUiContext) {
    val model = ctx.service(PYTHON_PACKAGES)
    val modules = remember(model, ctx.projectPath) { model?.modules(ctx.projectPath).orEmpty() }
    var selected by rememberSaveable { mutableStateOf(0) }
    val module = modules.getOrNull(selected) ?: modules.firstOrNull()

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.fillMaxSize().systemBarsPadding().imePadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = ctx::back) { Text("Back") }
                Text("Python packages", style = MaterialTheme.typography.titleLarge)
            }
            if (modules.size > 1) {
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    modules.forEachIndexed { index, item ->
                        FilterChip(
                            selected = item === module,
                            onClick = { selected = index },
                            label = { Text(item.name) },
                        )
                    }
                }
            }
            if (model == null || module == null) {
                Text("This project has no Python module.", Modifier.padding(24.dp))
            } else {
                ModulePackagesPane(model, Paths.get(module.dir.path), ctx)
            }
        }
    }
}

@Composable
private fun ModulePackagesPane(model: PythonPackagesModel, dir: Path, ctx: ScreenUiContext) {
    val scope = rememberCoroutineScope()
    val installing by model.installing.collectAsState()
    val pipRunning = dir.toAbsolutePath().normalize() in installing
    var packages by remember(dir) { mutableStateOf<ModulePackages?>(null) }
    var updates by remember(dir) { mutableStateOf<Map<String, String>>(emptyMap()) }
    var message by remember(dir) { mutableStateOf<String?>(null) }
    var checked by remember(dir) { mutableStateOf(false) }
    var busy by remember(dir) { mutableStateOf(false) }
    var input by rememberSaveable(dir.toString()) { mutableStateOf("") }

    // Also when an install someone else started ends.
    LaunchedEffect(dir, pipRunning) { packages = model.load(dir) }

    fun perform(action: suspend () -> String?) {
        if (busy) return
        busy = true
        message = null
        checked = false
        scope.launch {
            try {
                message = action()
                packages = model.load(dir)
            } finally {
                busy = false
            }
        }
    }

    fun add() {
        val requirement = input
        if (requirement.isBlank()) return
        perform { model.add(dir, requirement).also { if (it == null) input = "" } }
    }

    val shown = packages
    val problem = message ?: shown?.problem
    val idle = !busy && !pipRunning

    LazyColumn(
        Modifier.widthIn(max = 720.dp).fillMaxSize().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (!idle || shown == null) item(key = "progress") { LinearProgressIndicator(Modifier.fillMaxWidth()) }

        if (shown?.editable == true) item(key = "add") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    label = { Text("Package, such as requests") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        autoCorrectEnabled = false,
                        imeAction = ImeAction.Done,
                    ),
                    keyboardActions = KeyboardActions(onDone = { add() }),
                    modifier = Modifier.weight(1f),
                )
                Button(onClick = ::add, enabled = idle && input.isNotBlank()) { Text("Add") }
            }
        }

        if (problem != null) item(key = "problem") {
            Card(colors = CardDefaults.cardColors(MaterialTheme.colorScheme.errorContainer)) {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    Text(problem, style = MaterialTheme.typography.bodyMedium)
                    if (shown?.problem != null) {
                        TextButton(onClick = { perform { model.install(dir) } }, enabled = idle) { Text("Try again") }
                    }
                }
            }
        }

        if (shown != null) {
            item(key = "actions") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { ctx.openFile(shown.manifest.toString()) }) {
                        Text("Open ${shown.manifest.fileName}")
                    }
                    if (shown.rows.any { it.installed != null }) {
                        TextButton(
                            onClick = {
                                perform {
                                    val found = model.updates(dir)
                                    updates = found.orEmpty()
                                    checked = found?.isEmpty() == true
                                    if (found == null) "Could not check for updates." else null
                                }
                            },
                            enabled = idle,
                        ) { Text("Check for updates") }
                    }
                }
            }

            if (checked) item(key = "current") {
                Text("Every package is up to date.", style = MaterialTheme.typography.bodyMedium)
            }

            val (declared, others) = shown.rows.partition { it.requirement != null }
            if (declared.isEmpty()) item(key = "empty") {
                Text(
                    if (shown.editable) "No packages yet." else "No packages are listed in ${shown.manifest.fileName}.",
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            items(declared, key = { "declared ${it.requirement}" }) { row ->
                PackageItem(
                    row,
                    update = updates[normalize(row.name)]?.takeIf { shown.editable },
                    enabled = idle,
                    onUpdate = { version ->
                        perform { model.update(dir, row.name, version).also { updates = updates - normalize(row.name) } }
                    },
                    onRemove = if (shown.editable) ({ perform { model.remove(dir, row.name) } }) else null,
                )
            }
            if (others.isNotEmpty()) {
                item(key = "others") {
                    Text(
                        "Needed by these packages",
                        Modifier.padding(top = 16.dp),
                        style = MaterialTheme.typography.titleSmall,
                    )
                }
                items(others, key = { "other ${it.name}" }) { PackageItem(it, null, idle, {}, null) }
            }
        }
    }
}

@Composable
private fun PackageItem(
    row: PackageRow,
    update: String?,
    enabled: Boolean,
    onUpdate: (String) -> Unit,
    onRemove: (() -> Unit)?,
) {
    Card(Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 12.dp)) {
                Text(row.name, style = MaterialTheme.typography.titleMedium)
                Text(
                    listOfNotNull(
                        row.installed ?: "Not installed",
                        // The declaration says more than the version only when it is not a plain pin to it.
                        row.requirement?.takeIf { normalize(it) != normalize("${row.name}==${row.installed}") && it != row.name },
                    ).joinToString("  ·  "),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (update != null) {
                TextButton(onClick = { onUpdate(update) }, enabled = enabled) { Text("Update to $update") }
            }
            if (onRemove != null) TextButton(onClick = onRemove, enabled = enabled) { Text("Remove") }
        }
    }
}
