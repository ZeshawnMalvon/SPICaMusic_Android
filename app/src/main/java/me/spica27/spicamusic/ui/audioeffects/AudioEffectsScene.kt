package me.spica27.spicamusic.ui.audioeffects

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.SurroundSound
import androidx.compose.material.icons.filled.Waves
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import me.spica27.spicamusic.R
import me.spica27.spicamusic.ui.about.AboutScaffold
import me.spica27.spicamusic.ui.about.AboutSectionCard
import me.spica27.spicamusic.ui.theme.Shapes
import me.spica27.spicamusic.ui.theme.Spacing
import me.spica27.spicamusic.ui.widget.clickHighlight
import org.koin.compose.viewmodel.koinViewModel

/**
 * 音效设置页
 *
 * 均衡器（开关 + 预设 + 10 段增益）和响度归一化（开关）。
 * 视觉语言复用 [AboutScaffold] / [AboutSectionCard]，与设置页保持一致。
 */
@Composable
fun AudioEffectsScreen() {
    val viewModel: AudioEffectsViewModel = koinViewModel()

    val eqEnabled by viewModel.eqEnabled.collectAsStateWithLifecycle()
    val eqBands by viewModel.eqBands.collectAsStateWithLifecycle()
    val loudnessEnabled by viewModel.loudnessNormalizationEnabled.collectAsStateWithLifecycle()
    val loudnessTargetLufs by viewModel.loudnessTargetLufs.collectAsStateWithLifecycle()
    val reverbEnabled by viewModel.reverbEnabled.collectAsStateWithLifecycle()
    val reverbWet by viewModel.reverbWet.collectAsStateWithLifecycle()
    val reverbDamping by viewModel.reverbDamping.collectAsStateWithLifecycle()
    val reverbWidth by viewModel.reverbWidth.collectAsStateWithLifecycle()
    val spatialEnabled by viewModel.spatialEnabled.collectAsStateWithLifecycle()
    val spatialAmount by viewModel.spatialAmount.collectAsStateWithLifecycle()
    val vocalEnabled by viewModel.vocalEnabled.collectAsStateWithLifecycle()
    val vocalAmount by viewModel.vocalAmount.collectAsStateWithLifecycle()
    val bassEnabled by viewModel.bassEnabled.collectAsStateWithLifecycle()
    val bassAmount by viewModel.bassAmount.collectAsStateWithLifecycle()
    val dspBypassed by viewModel.dspBypassed.collectAsStateWithLifecycle()
    val cpuComparison by viewModel.cpuComparison.collectAsStateWithLifecycle()

    AboutScaffold(title = stringResource(R.string.settings_sound_effects)) {
        item {
            AboutSectionCard(
                title = stringResource(R.string.dsp_bypass_title),
                subtitle = stringResource(R.string.dsp_bypass_desc),
            ) {
                EffectSwitchRow(
                    title = stringResource(R.string.dsp_bypass_title),
                    subtitle = stringResource(R.string.dsp_bypass_desc),
                    icon = Icons.Default.GraphicEq,
                    checked = !dspBypassed,
                    onCheckedChange = { viewModel.setDspBypassed(!it) },
                )
                CpuCompareCard(
                    state = cpuComparison,
                    onStart = viewModel::runCpuComparison,
                )
            }
        }

        item {
            AboutSectionCard(
                title = stringResource(R.string.audio_effects_section_equalizer),
                subtitle = stringResource(R.string.audio_effects_subtitle),
            ) {
                EffectSwitchRow(
                    title = stringResource(R.string.audio_effects_eq_enable),
                    subtitle = stringResource(R.string.audio_effects_eq_enable_desc),
                    icon = Icons.Default.GraphicEq,
                    checked = eqEnabled,
                    onCheckedChange = viewModel::setEqEnabled,
                )
                AnimatedVisibility(
                    visible = eqEnabled,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    Column {
                        EqualizerPresets(onPreset = viewModel::applyPreset)
                        EqualizerBands(
                            bands = eqBands,
                            onBandChange = viewModel::setEqBandGain,
                        )
                    }
                }
            }
        }

        item {
            AboutSectionCard(title = stringResource(R.string.audio_effects_section_loudness)) {
                EffectSwitchRow(
                    title = stringResource(R.string.audio_effects_loudness_title),
                    subtitle = stringResource(R.string.audio_effects_loudness_desc),
                    icon = Icons.AutoMirrored.Filled.VolumeUp,
                    checked = loudnessEnabled,
                    onCheckedChange = viewModel::setLoudnessNormalizationEnabled,
                )
                AnimatedVisibility(visible = loudnessEnabled) {
                    Column {
                        LoudnessTargetSelector(
                            targetLufs = loudnessTargetLufs,
                            onTargetChange = viewModel::setLoudnessTargetLufs,
                        )
                        LoudnessSourceHint()
                    }
                }
            }
        }

        item {
            AboutSectionCard(title = stringResource(R.string.audio_effects_section_reverb)) {
                EffectSwitchRow(
                    title = stringResource(R.string.audio_effects_reverb_title),
                    subtitle = stringResource(R.string.audio_effects_reverb_desc),
                    icon = Icons.Default.Waves,
                    checked = reverbEnabled,
                    onCheckedChange = viewModel::setReverbEnabled,
                )
                AnimatedVisibility(visible = reverbEnabled) {
                    Column {
                        ReverbAmountSlider(
                            label = stringResource(R.string.audio_effects_reverb_wet),
                            value = reverbWet,
                            onValueChange = viewModel::setReverbWet,
                        )
                        ReverbAmountSlider(
                            label = stringResource(R.string.audio_effects_reverb_damping),
                            value = reverbDamping,
                            onValueChange = viewModel::setReverbDamping,
                        )
                        ReverbAmountSlider(
                            label = stringResource(R.string.audio_effects_reverb_width),
                            value = reverbWidth,
                            onValueChange = viewModel::setReverbWidth,
                        )
                    }
                }
            }
        }

        item {
            AboutSectionCard(title = stringResource(R.string.audio_effects_section_spatial)) {
                EffectSwitchRow(
                    title = stringResource(R.string.audio_effects_spatial_title),
                    subtitle = stringResource(R.string.audio_effects_spatial_desc),
                    icon = Icons.Default.SurroundSound,
                    checked = spatialEnabled,
                    onCheckedChange = viewModel::setSpatialEnabled,
                )
                AnimatedVisibility(visible = spatialEnabled) {
                    ReverbAmountSlider(
                        label = stringResource(R.string.audio_effects_spatial_amount),
                        value = spatialAmount,
                        onValueChange = viewModel::setSpatialAmount,
                    )
                }
            }
        }

        item {
            AboutSectionCard(title = stringResource(R.string.audio_effects_section_vocal)) {
                EffectSwitchRow(
                    title = stringResource(R.string.audio_effects_vocal_title),
                    subtitle = stringResource(R.string.audio_effects_vocal_desc),
                    icon = Icons.Default.Mic,
                    checked = vocalEnabled,
                    onCheckedChange = viewModel::setVocalEnabled,
                )
                AnimatedVisibility(visible = vocalEnabled) {
                    ReverbAmountSlider(
                        label = stringResource(R.string.audio_effects_vocal_amount),
                        value = vocalAmount,
                        onValueChange = viewModel::setVocalAmount,
                    )
                }
            }
        }

        item {
            AboutSectionCard(title = stringResource(R.string.audio_effects_section_bass)) {
                EffectSwitchRow(
                    title = stringResource(R.string.audio_effects_bass_title),
                    subtitle = stringResource(R.string.audio_effects_bass_desc),
                    icon = Icons.Default.Speaker,
                    checked = bassEnabled,
                    onCheckedChange = viewModel::setBassEnabled,
                )
                AnimatedVisibility(visible = bassEnabled) {
                    ReverbAmountSlider(
                        label = stringResource(R.string.audio_effects_bass_amount),
                        value = bassAmount,
                        onValueChange = viewModel::setBassAmount,
                    )
                }
            }
        }

        item {
            ResetRow(onReset = viewModel::resetToDefaults)
        }
    }
}

/** 音效开关行：左图标 + 标题副标题 + 右 Switch，整行可点。 */
@Composable
private fun EffectSwitchRow(
    title: String,
    subtitle: String,
    icon: ImageVector,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clickHighlight(onClick = { onCheckedChange(!checked) })
                .padding(horizontal = Spacing.Large, vertical = Spacing.Medium),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.Medium),
    ) {
        Box(
            modifier =
                Modifier
                    .size(46.dp)
                    .clip(Shapes.LargeCornerBasedShape)
                    .background(
                        if (checked) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHigh
                        },
                    ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint =
                    if (checked) {
                        MaterialTheme.colorScheme.onPrimaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
            )
        }
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors =
                SwitchDefaults.colors(
                    checkedTrackColor = MaterialTheme.colorScheme.primary,
                ),
        )
    }
}

/** 混响参数滑杆：0~100%，参数逐块平滑过渡，拖动过程无咔哒声。 */
@Composable
private fun ReverbAmountSlider(
    label: String,
    value: Float,
    onValueChange: (Float) -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.Large, vertical = Spacing.Small),
        verticalArrangement = Arrangement.spacedBy(Spacing.ExtraSmall),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "${(value * 100).toInt()}%",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary,
                fontWeight = FontWeight.SemiBold,
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = 0f..1f,
        )
    }
}

/** 预设方案：横向 FilterChip 快速套用。 */
@Composable
private fun EqualizerPresets(onPreset: (AudioEffectsViewModel.Preset) -> Unit) {
    val presets =
        listOf(
            AudioEffectsViewModel.Preset.POP to stringResource(R.string.preset_pop),
            AudioEffectsViewModel.Preset.ROCK to stringResource(R.string.preset_rock),
            AudioEffectsViewModel.Preset.CLASSICAL to stringResource(R.string.preset_classical),
            AudioEffectsViewModel.Preset.JAZZ to stringResource(R.string.preset_jazz),
        )
    Column(
        modifier = Modifier.padding(horizontal = Spacing.Large, vertical = Spacing.Small),
        verticalArrangement = Arrangement.spacedBy(Spacing.ExtraSmall),
    ) {
        Text(
            text = stringResource(R.string.presets_title),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.Small),
        ) {
            presets.forEach { (preset, label) ->
                FilterChip(
                    selected = false,
                    onClick = { onPreset(preset) },
                    label = { Text(label) },
                )
            }
        }
    }
}

/**
 * 参考响度来源说明。
 *
 * 以前这里显示"已分析 / 未分析"的进度并提供补算按钮；现在参考响度直接读文件里
 * 的 ReplayGain 标签，没有标签就没有值——不再有后台任务，也就没有进度可言。
 */
@Composable
private fun LoudnessSourceHint() {
    Text(
        text = stringResource(R.string.audio_effects_loudness_source),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = Spacing.Large, vertical = Spacing.Small),
    )
}

/** 目标响度选择：使用有明确行业含义的离散 LUFS 选项。 */
@Composable
private fun LoudnessTargetSelector(
    targetLufs: Float,
    onTargetChange: (Float) -> Unit,
) {
    val options =
        listOf(
            -14f to stringResource(R.string.audio_effects_loudness_target_streaming),
            -18f to stringResource(R.string.audio_effects_loudness_target_replaygain),
            -23f to stringResource(R.string.audio_effects_loudness_target_broadcast),
        )
    Column(
        modifier = Modifier.padding(horizontal = Spacing.Large, vertical = Spacing.Small),
        verticalArrangement = Arrangement.spacedBy(Spacing.ExtraSmall),
    ) {
        Text(
            text = stringResource(R.string.audio_effects_loudness_target),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.Small),
        ) {
            options.forEach { (value, label) ->
                FilterChip(
                    selected = kotlin.math.abs(targetLufs - value) < 0.01f,
                    onClick = { onTargetChange(value) },
                    label = { Text(label) },
                )
            }
        }
    }
}

/** 10 段均衡器：每段一根竖向滑杆，展示中心频率与当前增益。 */
@Composable
private fun EqualizerBands(
    bands: List<Float>,
    onBandChange: (Int, Float) -> Unit,
) {
    val frequencyLabels =
        listOf("31", "62", "125", "250", "500", "1k", "2k", "4k", "8k", "16k")
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.Medium, vertical = Spacing.Small),
        horizontalArrangement = Arrangement.spacedBy(Spacing.ExtraSmall),
    ) {
        for (index in 0 until 10) {
            val gain = bands.getOrElse(index) { 0f }
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Spacing.ExtraSmall),
            ) {
                Text(
                    text = "${gain.toInt()}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                VerticalBandSlider(
                    value = gain,
                    onValueChange = { onBandChange(index, it) },
                    modifier =
                        Modifier
                            .height(140.dp)
                            .fillMaxWidth(),
                )
                Text(
                    text = frequencyLabels[index],
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
    }
}

/**
 * 竖向滑杆：旋转 270° 并交换测量维度，让布局尺寸真正为"窄×高"，
 * 避免旋转后布局边界互相重叠导致触摸命中错位。
 */
@Composable
private fun VerticalBandSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = -12f..12f,
            // 绕中心旋转 270°，再交换测量维度：滑杆以父容器高度为轨道长度，
            // 布局尺寸报告为"窄×高"，并把旋转后的内容中心对齐回布局框中心
            modifier =
                Modifier
                    .graphicsLayer { rotationZ = 270f }
                    .layout { measurable, constraints ->
                        val placeable =
                            measurable.measure(
                                Constraints(
                                    minWidth = constraints.minHeight,
                                    maxWidth = constraints.maxHeight,
                                    minHeight = constraints.minWidth,
                                    maxHeight = constraints.maxWidth,
                                ),
                            )
                        layout(placeable.height, placeable.width) {
                            placeable.place(
                                x = (placeable.height - placeable.width) / 2,
                                y = (placeable.width - placeable.height) / 2,
                            )
                        }
                    },
        )
    }
}

/** CPU 对比卡片：一键测「DSP 开 / 直通」两态的进程 CPU 占用并显示差异。 */
@Composable
private fun CpuCompareCard(
    state: AudioEffectsViewModel.CpuComparison,
    onStart: () -> Unit,
) {
    Column(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = Spacing.Large, vertical = Spacing.Small),
        verticalArrangement = Arrangement.spacedBy(Spacing.Small),
    ) {
        Text(
            text = stringResource(R.string.dsp_cpu_compare_title),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = stringResource(R.string.dsp_cpu_compare_desc),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // 结果行（有两态数据时显示）
        val onValue = state.dspOnPercent
        val offValue = state.dspOffPercent
        if (onValue != null || offValue != null) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                onValue?.let {
                    Text(
                        text = stringResource(R.string.dsp_cpu_compare_on, it),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
                offValue?.let {
                    Text(
                        text = stringResource(R.string.dsp_cpu_compare_off, it),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                state.extraPercent?.let {
                    Text(
                        text = stringResource(R.string.dsp_cpu_compare_extra, it),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }
            }
        }

        state.error?.let {
            Text(
                text = it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        // 开始按钮：测量中禁用并显示进度文案
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(Shapes.ExtraLargeCornerBasedShape)
                    .background(MaterialTheme.colorScheme.primaryContainer)
                    .then(if (!state.measuring) Modifier.clickHighlight(onClick = onStart) else Modifier)
                    .padding(horizontal = Spacing.Large, vertical = Spacing.Medium),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Text(
                text =
                    if (state.measuring) {
                        val phase =
                            if (state.dspOnPercent == null) {
                                stringResource(R.string.dsp_cpu_compare_phase_on)
                            } else {
                                stringResource(R.string.dsp_cpu_compare_phase_off)
                            }
                        stringResource(R.string.dsp_cpu_compare_measuring, phase)
                    } else {
                        stringResource(R.string.dsp_cpu_compare_start)
                    },
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onPrimaryContainer,
            )
        }
    }
}

/** 恢复默认行。 */
@Composable
private fun ResetRow(onReset: () -> Unit) {
    Row(
        modifier =
            Modifier
                .fillMaxWidth()
                .clip(Shapes.ExtraLargeCornerBasedShape)
                .background(MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.86f))
                .clickHighlight(onClick = onReset)
                .padding(horizontal = Spacing.Large, vertical = Spacing.Large),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.Medium),
    ) {
        Box(
            modifier =
                Modifier
                    .size(46.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.errorContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Default.RestartAlt,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onErrorContainer,
            )
        }
        Text(
            text = stringResource(R.string.audio_effects_reset),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}
