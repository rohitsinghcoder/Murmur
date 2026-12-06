package com.murmur.app

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

/**
 * Personal Dictionary & Auto-Learning screen.
 * Manage custom vocabulary (names, tech terms, acronyms) and `wrong → right` speech corrections.
 */
@Composable
fun DictionaryScreen(
    memory: MemorySnapshot,
    autoLearn: Boolean,
    onAutoLearn: (Boolean) -> Unit,
    onBack: () -> Unit,
    onNotify: (String) -> Unit,
) {
    val ctx = LocalContext.current
    var addTab by remember { mutableIntStateOf(0) } // 0 = Word, 1 = Correction
    var wordInput by remember { mutableStateOf("") }
    var wrongInput by remember { mutableStateOf("") }
    var rightInput by remember { mutableStateOf("") }
    var confirmClear by remember { mutableStateOf(false) }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        LazyColumn(
            Modifier.fillMaxSize().imePadding(),
            contentPadding = PaddingValues(
                start = 20.dp,
                end = 20.dp,
                top = WindowInsets.statusBars.asPaddingValues().calculateTopPadding() + 8.dp,
                bottom = WindowInsets.navigationBars.exclude(WindowInsets.ime).asPaddingValues()
                    .calculateBottomPadding() + 32.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "top") {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = onBack, modifier = Modifier.offset(x = (-8).dp)) {
                            Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "Back")
                        }
                        Spacer(Modifier.weight(1f))
                        if (!memory.isEmpty) {
                            Box(Modifier.offset(x = 8.dp)) {
                                var menu by remember { mutableStateOf(false) }
                                IconButton(onClick = { menu = true }) {
                                    Icon(Icons.Rounded.MoreVert, contentDescription = "More")
                                }
                                DropdownMenu(
                                    expanded = menu,
                                    onDismissRequest = { menu = false },
                                    shape = RoundedCornerShape(20.dp),
                                    containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                                ) {
                                    DropdownMenuItem(
                                        text = { Text("Clear dictionary") },
                                        leadingIcon = { Icon(Icons.Rounded.Delete, contentDescription = null) },
                                        onClick = { menu = false; confirmClear = true },
                                    )
                                }
                            }
                        }
                    }
                    Column(Modifier.padding(start = 4.dp, top = 8.dp, bottom = 6.dp)) {
                        Text("Dictionary", style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            if (memory.isEmpty) "Teach Murmur your names, jargon & fixes"
                            else "${memory.vocab.size} words · ${memory.corrections.size} corrections",
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            item(key = "autolearn") {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Auto-learn from edits", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "Automatically learns when you fix a dictated word in any app or in History",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.size(12.dp))
                        Switch(checked = autoLearn, onCheckedChange = onAutoLearn)
                    }
                }
            }

            item(key = "add") {
                Surface(
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(Modifier.padding(18.dp).animateContentSize()) {
                        SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                            listOf("Word / Name", "Correction").forEachIndexed { idx, label ->
                                SegmentedButton(
                                    selected = addTab == idx,
                                    onClick = { addTab = idx },
                                    shape = SegmentedButtonDefaults.itemShape(idx, 2),
                                ) { Text(label, maxLines = 1) }
                            }
                        }
                        Spacer(Modifier.height(14.dp))
                        if (addTab == 0) {
                            DictInputField(
                                value = wordInput,
                                onValueChange = { wordInput = it },
                                placeholder = "e.g. Wispr Flow, GitHub, Murmur, ADB",
                            )
                            Spacer(Modifier.height(10.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "Separate multiple with commas",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                Button(
                                    onClick = {
                                        val count = PersonalMemory.addVocabBulk(ctx, wordInput)
                                        if (count > 0) {
                                            wordInput = ""
                                            onNotify("Added $count word${if (count == 1) "" else "s"}")
                                        }
                                    },
                                    enabled = wordInput.trim().length >= 2,
                                    shape = RoundedCornerShape(14.dp),
                                ) {
                                    Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                                    Spacer(Modifier.size(6.dp))
                                    Text("Add")
                                }
                            }
                        } else {
                            DictInputField(
                                value = wrongInput,
                                onValueChange = { wrongInput = it },
                                placeholder = "Heard wrong (e.g. wisper flow)",
                            )
                            Spacer(Modifier.height(8.dp))
                            DictInputField(
                                value = rightInput,
                                onValueChange = { rightInput = it },
                                placeholder = "Type instead (e.g. Wispr Flow)",
                            )
                            Spacer(Modifier.height(10.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    "Applied both in Cloud & Offline",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                Button(
                                    onClick = {
                                        val ok = PersonalMemory.addCorrection(ctx, wrongInput, rightInput, autoLearned = false)
                                        if (ok) {
                                            val msg = "${wrongInput.trim()} → ${rightInput.trim()}"
                                            wrongInput = ""
                                            rightInput = ""
                                            onNotify("Added: $msg")
                                        }
                                    },
                                    enabled = wrongInput.isNotBlank() && rightInput.isNotBlank(),
                                    shape = RoundedCornerShape(14.dp),
                                ) {
                                    Icon(Icons.Rounded.Add, null, Modifier.size(18.dp))
                                    Spacer(Modifier.size(6.dp))
                                    Text("Save")
                                }
                            }
                        }
                    }
                }
            }

            if (memory.corrections.isNotEmpty()) {
                item(key = "corr-header") {
                    Text(
                        "Corrections",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                    )
                }
                items(memory.corrections, key = { "corr-${it.wrong.lowercase()}" }) { rule ->
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth().animateItem(),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        "${rule.wrong}  →  ${rule.right}",
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    if (rule.autoLearned) {
                                        Spacer(Modifier.size(8.dp))
                                        AutoBadge()
                                    }
                                }
                            }
                            IconButton(onClick = { PersonalMemory.removeCorrection(ctx, rule.wrong) }) {
                                Icon(
                                    Icons.Rounded.Close,
                                    contentDescription = "Remove correction",
                                    modifier = Modifier.size(18.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            if (memory.vocab.isNotEmpty()) {
                item(key = "vocab-header") {
                    Text(
                        "Vocabulary",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 4.dp, top = 8.dp),
                    )
                }
                items(memory.vocab, key = { "vocab-${it.word.lowercase()}" }) { entry ->
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth().animateItem(),
                    ) {
                        Row(
                            Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                entry.word,
                                style = MaterialTheme.typography.bodyLarge,
                                modifier = Modifier.weight(1f),
                            )
                            if (entry.autoLearned) {
                                AutoBadge()
                                Spacer(Modifier.size(4.dp))
                            }
                            IconButton(onClick = { PersonalMemory.removeVocab(ctx, entry.word) }) {
                                Icon(
                                    Icons.Rounded.Close,
                                    contentDescription = "Remove word",
                                    modifier = Modifier.size(18.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("Clear dictionary?") },
            text = { Text("All ${memory.totalCount} saved words and corrections will be removed.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    PersonalMemory.clearAll(ctx)
                }) { Text("Clear") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
            shape = RoundedCornerShape(28.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        )
    }
}

@Composable
private fun AutoBadge() {
    Box(
        Modifier
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.secondaryContainer)
            .padding(horizontal = 8.dp, vertical = 2.dp),
    ) {
        Text(
            "Auto",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }
}

@Composable
private fun DictInputField(value: String, onValueChange: (String) -> Unit, placeholder: String) {
    val style = MaterialTheme.typography.bodyLarge
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHighest,
        modifier = Modifier.fillMaxWidth(),
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = style.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            decorationBox = { inner ->
                Box {
                    if (value.isEmpty()) {
                        Text(
                            placeholder,
                            style = style,
                            color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        )
                    }
                    inner()
                }
            },
        )
    }
}
