package com.hpz.llmdockchat.feature.modelpicker

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.hpz.llmdockchat.core.ui.theme.LlmTheme
import com.hpz.llmdockchat.core.ui.theme.MonoFontFamily
import com.hpz.llmdockchat.data.model.Engine
import com.hpz.llmdockchat.data.model.ModelOption
import com.hpz.llmdockchat.data.model.ModelRef
import com.hpz.llmdockchat.data.model.ProviderGroup
import com.hpz.llmdockchat.data.model.ServiceSummary
import com.hpz.llmdockchat.data.model.engine
import com.hpz.llmdockchat.data.model.wireValue

/**
 * The model picker, shared by [com.hpz.llmdockchat.feature.newchat.NewChatScreen]
 * (choosing a model for a brand-new thread) and
 * [com.hpz.llmdockchat.feature.thread.ThreadScreen] (switching mid-thread,
 * the mid-thread switch. Grown out of the new-chat sheet's own flat,
  * minimal build once it existed to own the job, without touching
  * [ModelOption], the repositories the two screens read from, or
  * `ConversationsRepository.create`'s signature: this composable only takes
  * richer input than the original did.
 *
 * [services] is unfiltered — every row `GET /api/services` returned, not just
 * chat-capable ones — so an embedding service or `open-webui` never reaches
 * this composable only by the caller doing it right; this filters for itself
 * too, so a picker instantiated against the raw list can never show one
 * (belt-and-suspenders with [ServiceSummary.isChatCapable]).
 *
 * Local rows are further filtered to running services only — a later
  * owner-requested deviation from the original grey-and-disabled "Stopped"
  * section: a service that isn't running is noise here, not a choice —
  * starting one is the Models tab's guarded action, reached from the Models
 * tab, not this sheet. The OpenRouter group is unaffected — those models
 * are always reachable, so there is no "stopped" state to filter.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelPickerSheet(
    services: List<ServiceSummary>,
    remoteModels: List<ModelOption.Remote>,
    remoteModelsConfigured: Boolean,
    onSelect: (ModelOption) -> Unit,
    onDismiss: () -> Unit,
    selectedRef: ModelRef? = null,
    providerGroups: List<ProviderGroup> = emptyList(),
) {
    val colors = LlmTheme.colors
    // Favourites first; sortedByDescending is stable, so the server's own
    // host-port ordering holds otherwise.
    val running = runningChatCapable(services)

    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = colors.surface,
        modifier = Modifier.testTag("model_picker_sheet"),
    ) {
        // C3: the sheet draws behind the navigation bar, so without this
        // its last row is unreachable under the 44 dp button bar.
        LazyColumn(Modifier.fillMaxWidth().navigationBarsPadding()) {
            item { ModelPickerSectionHeader("Running") }
            if (running.isEmpty()) {
                item {
                    Text(
                        NOTHING_RUNNING_TEXT,
                        color = colors.amber,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)
                            .testTag("model_picker_nothing_running"),
                    )
                }
            }
            items(running, key = { "running:${it.name}" }) { service ->
                LocalServiceRow(
                    service = service,
                    selected = selectedRef == ModelRef.Local(service.name),
                    onClick = { onSelect(ModelOption.LocalService(service.name, service.status)) },
                )
            }

            if (remoteModelsConfigured && remoteModels.isNotEmpty()) {
                item { ModelPickerSectionHeader("OpenRouter") }
                items(remoteModels, key = { "remote:${it.modelId}" }) { option ->
                    HostedModelRow(
                        label = option.label,
                        modelId = option.modelId,
                        dot = colors.engineOpenRouter.foreground,
                        testTag = "model_option_${option.modelId}",
                        selected = selectedRef == ModelRef.OpenRouter(option.modelId),
                        onClick = { onSelect(option) },
                    )
                }
            }

            providerGroups.forEach { group ->
                item(key = "provider-header:${group.id}") { ModelPickerSectionHeader(group.name) }
                items(group.models, key = { "provider:${it.ref.wireValue}" }) { option ->
                    HostedModelRow(
                        label = option.label,
                        modelId = option.modelId,
                        dot = colors.engineProvider.foreground,
                        testTag = "model_option_${option.ref.wireValue}",
                        selected = selectedRef == option.ref,
                        onClick = { onSelect(option) },
                    )
                }
            }

            item { Spacer(Modifier.height(16.dp)) }
        }
    }
}

/** Only ever called with a running service: there is no stopped/disabled row state. */
@Composable
private fun LocalServiceRow(service: ServiceSummary, selected: Boolean, onClick: () -> Unit) {
    val colors = LlmTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (selected) colors.accentDeep.copy(alpha = 0.25f) else colors.surface)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag("model_option_${service.name}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(colors.green))
        Column(Modifier.weight(1f)) {
            Text(
                service.name,
                color = colors.fg,
                fontFamily = MonoFontFamily,
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                "${service.engine.label()} · :${service.port}",
                color = colors.subtle,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        if (selected) Text("✓", color = colors.accent, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun HostedModelRow(
    label: String,
    modelId: String,
    dot: androidx.compose.ui.graphics.Color,
    testTag: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val colors = LlmTheme.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(if (selected) colors.accentDeep.copy(alpha = 0.25f) else colors.surface)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
        Column(Modifier.weight(1f)) {
            Text(label, color = colors.fg, style = MaterialTheme.typography.bodyMedium)
            Text(
                modelId,
                color = colors.subtle,
                fontFamily = MonoFontFamily,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (selected) Text("✓", color = colors.accent, style = MaterialTheme.typography.titleMedium)
    }
}

/** The owner-approved wording for the local-only empty state. */
internal const val NOTHING_RUNNING_TEXT = "No LLM-Dock models are running at this time."

/**
 * Chat-capable AND currently running — the only local services the picker
 * ever renders; there is no "Stopped" section. Pulled out of
 * the composable so it's testable on the JVM without Compose.
 */
internal fun runningChatCapable(services: List<ServiceSummary>): List<ServiceSummary> =
    services.filter { it.isChatCapable && it.isRunning }.sortedByDescending { it.favorite }

@Composable
private fun ModelPickerSectionHeader(title: String) {
    Text(
        title,
        color = LlmTheme.colors.subtle,
        style = MaterialTheme.typography.labelMedium,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
    )
}

private fun Engine.label(): String = when (this) {
    Engine.LLAMA_CPP -> "llama.cpp"
    Engine.IK_LLAMA_CPP -> "ik_llama.cpp"
    Engine.VLLM -> "vLLM"
    Engine.DS4 -> "ds4"
    Engine.TABBYAPI -> "TabbyAPI / EXL3"
    Engine.NINFER -> "NInfer"
    Engine.SGLANG -> "SGLang"
    Engine.MAYA -> "Maya"
    Engine.BASALT -> "Basalt"
    Engine.OPEN_ROUTER -> "OpenRouter"
    Engine.PROVIDER -> "Provider"
    Engine.UNKNOWN -> "Unknown"
}
