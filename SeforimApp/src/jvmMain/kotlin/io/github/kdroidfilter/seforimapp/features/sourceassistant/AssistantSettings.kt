package io.github.kdroidfilter.seforimapp.features.sourceassistant

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.jetbrains.jewel.ui.component.DefaultButton
import org.jetbrains.jewel.ui.component.Text
import seforimapp.seforimapp.generated.resources.*

@Composable
internal fun SettingsHeading(
    title: StringResource,
    colors: SourcePalette,
) {
    Text(stringResource(title), color = colors.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
}

@Composable
private fun Choices(
    labels: List<String>,
    selected: Int,
    colors: SourcePalette,
    enabled: Boolean = true,
    choose: (Int) -> Unit,
) {
    val shape = RoundedCornerShape(8.dp)
    Row(
        Modifier.fillMaxWidth().background(colors.tint, shape).padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        labels.forEachIndexed { index, label ->
            val active = index == selected
            Text(
                label,
                Modifier
                    .weight(1f)
                    .clip(shape)
                    .background(if (active) colors.surface else Color.Transparent)
                    .border(1.dp, if (active) colors.border else Color.Transparent, shape)
                    .clickable(enabled = enabled) { choose(index) }
                    .padding(vertical = 6.dp),
                color = if (active) colors.text else colors.secondary,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                textAlign = TextAlign.Center,
                fontSize = 13.sp,
            )
        }
    }
}

@Composable
internal fun AnswerSelector(
    options: AssistantOptions,
    update: (AssistantOptions) -> Unit,
    colors: SourcePalette,
) {
    Choices(
        listOf(stringResource(Res.string.sa_short), stringResource(Res.string.sa_full)),
        if (options.full) 1 else 0,
        colors,
    ) { update(options.copy(full = it == 1)) }
}

@Composable
internal fun AssistantSettings(
    colors: SourcePalette,
    options: AssistantOptions,
    update: (AssistantOptions) -> Unit,
    apiKey: String,
    onKey: (String) -> Unit,
    canSwitch: Boolean,
    localControls: @Composable () -> Unit,
) {
    @Composable
    fun label(resource: StringResource) {
        Text(stringResource(resource), color = colors.secondary, fontSize = 13.sp, lineHeight = 19.sp)
    }

    val panel = Modifier.fillMaxWidth().border(1.dp, colors.border, RoundedCornerShape(12.dp)).padding(12.dp)
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(panel, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            SettingsHeading(Res.string.sa_provider, colors)
            Choices(
                listOf(stringResource(Res.string.sa_local), stringResource(Res.string.sa_api)),
                if (options.api) 1 else 0,
                colors,
                canSwitch,
            ) { update(options.copy(api = it == 1)) }
            if (options.api) {
                label(Res.string.sa_privacy)
                ApiFields(options, update, apiKey, onKey, colors)
            } else {
                label(Res.string.sa_local_hint)
                localControls()
            }
        }
        Column(panel, verticalArrangement = Arrangement.spacedBy(9.dp)) {
            SettingsHeading(Res.string.sa_research, colors)
            label(Res.string.sa_mode)
            AnswerSelector(options, update, colors)
            label(if (options.full) Res.string.sa_full_hint else Res.string.sa_short_hint)
            label(Res.string.sa_depth)
            val rounds = listOf(2, 5, 8)
            Choices(
                listOf(Res.string.sa_quick, Res.string.sa_normal, Res.string.sa_deep).map { stringResource(it) },
                rounds.indexOf(options.rounds),
                colors,
            ) { update(options.copy(rounds = rounds[it])) }
            Text(stringResource(Res.string.sa_max_rounds, options.rounds), color = colors.secondary, fontSize = 12.sp)
            label(Res.string.sa_count)
            val limits = listOf(1, 3, 5, 8)
            Choices(limits.map { it.toString() }, limits.indexOf(options.limit), colors) { update(options.copy(limit = limits[it])) }
            label(Res.string.sa_search_scope)
            Choices(
                listOf(stringResource(Res.string.sa_preferred), stringResource(Res.string.sa_only)),
                if (options.baseOnly) 1 else 0,
                colors,
            ) { update(options.copy(baseOnly = it == 1)) }
        }
        label(Res.string.sa_automatic)
    }
}

@Composable
private fun ApiFields(
    options: AssistantOptions,
    update: (AssistantOptions) -> Unit,
    apiKey: String,
    onKey: (String) -> Unit,
    colors: SourcePalette,
) {
    val scope = rememberCoroutineScope()
    var status by remember(options.endpoint, options.model, apiKey) { mutableStateOf<StringResource?>(null) }
    val checking = status == Res.string.sa_checking

    @Composable
    fun field(
        label: StringResource,
        value: String,
        secret: Boolean = false,
        change: (String) -> Unit,
    ) {
        Text(stringResource(label), color = colors.text, fontSize = 13.sp)
        CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
            BasicTextField(
                value,
                { change(it.trim()) },
                Modifier.fillMaxWidth().border(1.dp, colors.border, RoundedCornerShape(7.dp)).padding(9.dp),
                enabled = !checking,
                singleLine = true,
                textStyle = TextStyle(color = colors.text, fontSize = 13.sp),
                cursorBrush = SolidColor(colors.accent),
                visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
            )
        }
    }

    val endpoints = listOf(AssistantOptions().endpoint, "https://api.openai.com/v1")
    Choices(
        listOf(stringResource(Res.string.sa_local_url), stringResource(Res.string.sa_remote_url)),
        endpoints.indexOf(options.endpoint),
        colors,
        !checking,
    ) { update(options.copy(endpoint = endpoints[it])) }
    field(Res.string.sa_server, options.endpoint) { update(options.copy(endpoint = it)) }
    val valid = completionUri(options.endpoint) != null
    if (!valid) Text(stringResource(Res.string.sa_invalid), color = colors.secondary, fontSize = 12.sp)
    field(Res.string.sa_model_id, options.model) { update(options.copy(model = it)) }
    field(Res.string.sa_key, apiKey, true, onKey)
    DefaultButton(
        enabled = valid && options.model.isNotBlank() && !checking,
        onClick = {
            status = Res.string.sa_checking
            scope.launch {
                status =
                    try {
                        if (ApiModel(options, apiKey).checkConnection()) Res.string.sa_connected else Res.string.sa_failed
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        Res.string.sa_failed
                    }
            }
        },
    ) { Text(stringResource(Res.string.sa_test)) }
    status?.let { Text(stringResource(it), color = colors.secondary, fontSize = 13.sp) }
}
