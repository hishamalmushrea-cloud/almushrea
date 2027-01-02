package com.yugahashimoto.andcode.feature.selfdev

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.almushrea.selfdev.json.JsonArray
import com.almushrea.selfdev.json.JsonBool
import com.almushrea.selfdev.json.JsonString
import com.almushrea.selfdev.json.toPlainString
import com.almushrea.selfdev.model.ActionSpec
import com.almushrea.selfdev.model.FeaturePackage
import com.almushrea.selfdev.model.UiNode
import com.almushrea.selfdev.runtime.DynamicRuntime
import com.almushrea.selfdev.runtime.Effect

/**
 * Renders a dynamic feature's declarative UI tree with real Compose components.
 * The tree comes from the (validated, checksummed) manifest — never from code — so a
 * feature update changes this screen without any APK reinstall. [refreshKey] changes
 * trigger re-reading runtime state after actions mutate it.
 */
@Composable
fun SelfDevFeatureView(
    pkg: FeaturePackage,
    runtime: DynamicRuntime,
    refreshKey: Int,
    onChanged: () -> Unit,
) {
    val context = LocalContext.current

    fun handleEffects(effects: List<Effect>) {
        for (effect in effects) {
            when (effect) {
                is Effect.Toast -> Toast.makeText(context, effect.text, Toast.LENGTH_SHORT).show()
                is Effect.Fault ->
                    Toast.makeText(
                        context,
                        "Feature fault: ${effect.message}",
                        Toast.LENGTH_LONG,
                    ).show()
                is Effect.Navigate ->
                    Toast.makeText(
                        context,
                        "→ ${effect.screen}",
                        Toast.LENGTH_SHORT,
                    ).show()
                is Effect.OpenUrl -> {
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(effect.url))
                    context.startActivity(intent)
                }
                is Effect.StateChanged, is Effect.ToolOutput -> onChanged()
            }
        }
    }

    UiNodeView(pkg.ui, runtime, refreshKey, onEffect = ::handleEffects)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UiNodeView(
    node: UiNode,
    runtime: DynamicRuntime,
    refreshKey: Int,
    onEffect: (List<Effect>) -> Unit,
) {
    // Touch refreshKey so state mutations re-render bound content.
    val tick = refreshKey

    fun dispatch() = onEffect(runtime.dispatch(node.onClick))

    when (node.type) {
        "column" ->
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth(),
            ) { node.children.forEach { UiNodeView(it, runtime, tick, onEffect) } }

        "row" ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                node.children.forEach { UiNodeView(it, runtime, tick, onEffect) }
            }

        "text" -> UiTextNode(node, runtime)

        "button" -> UiButtonNode(node) { dispatch() }

        "textField", "searchField" -> UiTextFieldNode(node, runtime)

        "list" -> UiListNode(node, runtime)

        "card" ->
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(modifier = Modifier.padding(12.dp)) {
                    node.children.forEach { UiNodeView(it, runtime, tick, onEffect) }
                }
            }

        "divider" -> HorizontalDivider()

        "chip" ->
            AssistChip(
                onClick = { dispatch() },
                label = { Text(node.text.orEmpty()) },
            )

        "icon" ->
            Text(
                text = (node.props["name"] as? JsonString)?.value ?: node.text.orEmpty(),
                style = MaterialTheme.typography.bodyMedium,
            )

        else -> Text(node.text.orEmpty())
    }
}

/** Static/bound text node: resolves bindState against runtime state. */
@Composable
private fun UiTextNode(
    node: UiNode,
    runtime: DynamicRuntime,
) {
    val bindKey = (node.props["bindState"] as? JsonString)?.value
    val text =
        if (bindKey != null) {
            when (val v = runtime.state[bindKey]) {
                is JsonArray -> v.items.joinToString("\n") { it.toPlainString() }
                null -> ""
                else -> v.toPlainString()
            }
        } else {
            node.text.orEmpty()
        }
    val bold = (node.props["bold"] as? JsonBool)?.value == true
    val style =
        when ((node.props["size"] as? JsonString)?.value) {
            "title" -> MaterialTheme.typography.headlineSmall
            "subtitle" -> MaterialTheme.typography.titleMedium
            else -> MaterialTheme.typography.bodyMedium
        }
    Text(
        text = text,
        style = style,
        fontWeight = if (bold) FontWeight.Bold else null,
    )
}

/** Filled/outlined button node dispatching its onClick actions. */
@Composable
private fun UiButtonNode(
    node: UiNode,
    onAction: () -> Unit,
) {
    val label = node.text.orEmpty()
    if ((node.props["variant"] as? JsonString)?.value == "outlined") {
        OutlinedButton(onClick = { onAction() }) { Text(label) }
    } else {
        Button(onClick = { onAction() }) { Text(label) }
    }
}

/** Text input node mirrored into runtime state under "input:<id>". */
@Composable
private fun UiTextFieldNode(
    node: UiNode,
    runtime: DynamicRuntime,
) {
    val fieldId = node.id ?: "field"
    val mirrored = (runtime.state["input:$fieldId"] as? JsonString)?.value ?: ""
    var value by remember(node.id) { mutableStateOf(mirrored) }
    OutlinedTextField(
        value = value,
        onValueChange = { newValue ->
            value = newValue
            // Mirror the edit into runtime state so {"$input": id} resolves it.
            runtime.dispatch(
                listOf(
                    ActionSpec(
                        "set",
                        mapOf(
                            "key" to JsonString("input:$fieldId"),
                            "value" to JsonString(newValue),
                        ),
                    ),
                ),
            )
        },
        label = { Text((node.props["hint"] as? JsonString)?.value ?: fieldId) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
}

/** Bullet list node bound to a JsonArray state entry. */
@Composable
private fun UiListNode(
    node: UiNode,
    runtime: DynamicRuntime,
) {
    val itemsKey = (node.props["itemsState"] as? JsonString)?.value
    val items = (
        (runtime.state[itemsKey] as? JsonArray)?.items
            ?.map { it.toPlainString() } ?: emptyList()
    )
    val emptyText = (node.props["emptyText"] as? JsonString)?.value
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        if (items.isEmpty()) {
            if (emptyText != null) {
                Text(emptyText, style = MaterialTheme.typography.bodyMedium)
            }
        } else {
            items.forEach { item ->
                Text("• $item", style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}
