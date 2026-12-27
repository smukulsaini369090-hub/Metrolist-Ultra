/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.shared.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.metrolist.shared.audio.AudioRouteCategory
import com.metrolist.shared.audio.AudiophileAutopilot
import com.metrolist.shared.generated.resources.Res
import com.metrolist.shared.generated.resources.audio_telemetry_codec_bitrate
import com.metrolist.shared.generated.resources.audio_telemetry_codec_only
import com.metrolist.shared.generated.resources.audio_telemetry_flac_compact
import com.metrolist.shared.generated.resources.audio_telemetry_flac_hires
import com.metrolist.shared.generated.resources.audio_telemetry_flac_short
import com.metrolist.shared.generated.resources.audio_telemetry_loading
import com.metrolist.shared.generated.resources.audio_telemetry_stream
import com.metrolist.shared.generated.resources.audio_telemetry_stream_compact
import com.metrolist.shared.generated.resources.autopilot_menu_auto
import com.metrolist.shared.generated.resources.autopilot_route_bt
import com.metrolist.shared.generated.resources.autopilot_route_car
import com.metrolist.shared.generated.resources.autopilot_route_home_audio
import com.metrolist.shared.generated.resources.autopilot_route_speaker
import com.metrolist.shared.generated.resources.autopilot_route_usb
import com.metrolist.shared.generated.resources.autopilot_route_usb_bp
import com.metrolist.shared.generated.resources.autopilot_route_wired
import com.metrolist.shared.generated.resources.autopilot_short_prefix
import com.metrolist.shared.generated.resources.autopilot_tune_eq
import com.metrolist.shared.generated.resources.crystal_clarity_off_cd
import com.metrolist.shared.generated.resources.crystal_clarity_on_cd
import com.metrolist.shared.generated.resources.crystal_clarity_short
import com.metrolist.shared.generated.resources.pure_direct_short
import com.metrolist.shared.generated.resources.studio_dsp_preset_bass
import com.metrolist.shared.generated.resources.studio_dsp_preset_custom
import com.metrolist.shared.generated.resources.studio_dsp_preset_flat
import com.metrolist.shared.generated.resources.studio_dsp_preset_vocal
import com.metrolist.shared.generated.resources.studio_dsp_short_bass
import com.metrolist.shared.generated.resources.studio_dsp_short_car
import com.metrolist.shared.generated.resources.studio_dsp_short_custom
import com.metrolist.shared.generated.resources.studio_dsp_short_direct
import com.metrolist.shared.generated.resources.studio_dsp_short_flat
import com.metrolist.shared.generated.resources.studio_dsp_short_hall
import com.metrolist.shared.generated.resources.studio_dsp_short_vocal
import com.metrolist.shared.generated.resources.ultra_profile_concert_hall
import com.metrolist.shared.settings.Settings
import com.metrolist.shared.settings.StudioDspPreset
import com.metrolist.shared.ui.equalizer.MetroEqDialog
import com.metrolist.shared.ui.icons.MetrolistIcons
import com.metrolist.shared.youtube.playback.PlaybackResource
import org.jetbrains.compose.resources.stringResource

/**
 * Displays live stream telemetry (codec, bit depth/sample rate, itag, bitrate) alongside a
 * compact one-tap Autopilot / Route / DSP pill and direct MetroEq 10-band editor shortcut.
 */
@Composable
fun PlayerAudioTelemetryRow(
    resource: PlaybackResource?,
    contentColor: Color,
    modifier: Modifier = Modifier,
) {
    val isLossless =
        resource?.mimeType?.contains("flac", ignoreCase = true) == true ||
            resource?.codecs?.contains("flac", ignoreCase = true) == true

    val autopilotState by AudiophileAutopilot.state.collectAsState()
    val decision = autopilotState.decision
    val isAutoActive = autopilotState.autopilotEnabled && !autopilotState.isManualOverride
    val haptic = LocalHapticFeedback.current

    var menuExpanded by remember { mutableStateOf(false) }
    var showMetroEqDialog by remember { mutableStateOf(false) }

    val usbBitPerfect =
        autopilotState.activeRoute.category == AudioRouteCategory.USB_DAC &&
            autopilotState.activeRoute.usbBitPerfectActive &&
            autopilotState.isBitPerfectEligible
    val routeLabel =
        when (autopilotState.activeRoute.category) {
            AudioRouteCategory.CAR_AUTO -> {
                stringResource(Res.string.autopilot_route_car)
            }

            AudioRouteCategory.USB_DAC -> {
                if (usbBitPerfect) {
                    stringResource(Res.string.autopilot_route_usb_bp)
                } else {
                    stringResource(Res.string.autopilot_route_usb)
                }
            }

            AudioRouteCategory.HOME_AUDIO -> {
                stringResource(Res.string.autopilot_route_home_audio)
            }

            AudioRouteCategory.BLUETOOTH -> {
                stringResource(Res.string.autopilot_route_bt)
            }

            AudioRouteCategory.WIRED -> {
                stringResource(Res.string.autopilot_route_wired)
            }

            AudioRouteCategory.SPEAKER -> {
                stringResource(Res.string.autopilot_route_speaker)
            }
        }

    val crystalClarityActive = autopilotState.crystalClarityParams.enabled
    val concertHallActive = autopilotState.concertHallParams.enabled
    val crystalLabel = stringResource(Res.string.crystal_clarity_short)
    val crystalCd =
        if (crystalClarityActive) {
            stringResource(Res.string.crystal_clarity_on_cd)
        } else {
            stringResource(Res.string.crystal_clarity_off_cd)
        }
    val presetShortLabel =
        when {
            crystalClarityActive -> crystalLabel
            decision.pureDirect -> stringResource(Res.string.studio_dsp_short_direct)
            concertHallActive -> stringResource(Res.string.studio_dsp_short_hall)
            !decision.dspEnabled -> stringResource(Res.string.studio_dsp_short_flat)
            decision.preset == StudioDspPreset.STUDIO_VOCAL_CLARITY -> stringResource(Res.string.studio_dsp_short_vocal)
            decision.preset == StudioDspPreset.DEEP_SUB_BASS -> stringResource(Res.string.studio_dsp_short_bass)
            decision.preset == StudioDspPreset.CAR_CABIN -> stringResource(Res.string.studio_dsp_short_car)
            decision.preset == StudioDspPreset.CUSTOM -> stringResource(Res.string.studio_dsp_short_custom)
            else -> stringResource(Res.string.studio_dsp_short_flat)
        }

    val autoPrefix = stringResource(Res.string.autopilot_short_prefix)
    val pillLabel =
        when {
            crystalClarityActive && isAutoActive && !autopilotState.isCrystalManualOverride -> "$autoPrefix • $routeLabel • $crystalLabel"
            crystalClarityActive -> "$routeLabel • $crystalLabel"
            usbBitPerfect && decision.pureDirect && isAutoActive -> "$autoPrefix • $routeLabel"
            usbBitPerfect && decision.pureDirect -> routeLabel
            isAutoActive -> "$autoPrefix • $routeLabel • $presetShortLabel"
            else -> "$routeLabel • $presetShortLabel"
        }

    val badgeContainer =
        if (isLossless) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
        } else {
            contentColor.copy(alpha = 0.12f)
        }
    val badgeContent =
        if (isLossless) {
            MaterialTheme.colorScheme.primary
        } else {
            contentColor.copy(alpha = 0.88f)
        }

    BoxWithConstraints(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        val compact = maxWidth < 340.dp
        val telemetryText = formatTelemetryLabel(resource, isLossless, compact = compact)
        val itemSpacing = if (compact) 4.dp else 6.dp
        val badgeHPad = if (compact) 5.dp else 7.dp
        val pillHPad = if (compact) 5.dp else 6.dp
        val crystalHPad = if (compact) 5.dp else 7.dp

        Row(
            horizontalArrangement = Arrangement.spacedBy(itemSpacing),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Surface(
                color = badgeContainer,
                contentColor = badgeContent,
                shape = RoundedCornerShape(6.dp),
                modifier = Modifier.weight(1f, fill = false),
            ) {
                Text(
                    text = telemetryText,
                    style =
                        MaterialTheme.typography.labelSmall.copy(
                            fontSize = 10.sp,
                            fontWeight = if (isLossless) FontWeight.Bold else FontWeight.Medium,
                            letterSpacing = if (compact) 0.sp else 0.2.sp,
                        ),
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(horizontal = badgeHPad, vertical = 3.dp),
                )
            }

            Box {
                Surface(
                    color =
                        if (isAutoActive || decision.pureDirect || decision.dspEnabled) {
                            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.34f)
                        } else {
                            contentColor.copy(alpha = 0.12f)
                        },
                    contentColor = contentColor.copy(alpha = 0.92f),
                    shape = RoundedCornerShape(6.dp),
                    modifier = Modifier.clickable { menuExpanded = true },
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = pillHPad, vertical = 3.dp),
                        horizontalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = MetrolistIcons.Outlined.Tune,
                            contentDescription = null,
                            modifier = Modifier.size(11.dp),
                        )
                        Text(
                            text = pillLabel,
                            style =
                                MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false },
                ) {
                    DspPresetMenuItem(
                        label = stringResource(Res.string.autopilot_menu_auto),
                        selected = isAutoActive && !Settings.shared.equalizerEnabled,
                        onClick = {
                            AudiophileAutopilot.enableAuto()
                            menuExpanded = false
                        },
                    )
                    DspPresetMenuItem(
                        label = stringResource(Res.string.ultra_profile_concert_hall),
                        selected = !isAutoActive && !decision.pureDirect && decision.dspEnabled && decision.preset == StudioDspPreset.CONCERT_HALL,
                        onClick = {
                            Settings.shared.equalizerEnabled = false
                            AudiophileAutopilot.setManualOverride(
                                pureDirect = false,
                                dspEnabled = true,
                                preset = StudioDspPreset.CONCERT_HALL,
                            )
                            menuExpanded = false
                        },
                    )
                    DspPresetMenuItem(
                        label = stringResource(Res.string.pure_direct_short),
                        selected = !isAutoActive && decision.pureDirect,
                        onClick = {
                            Settings.shared.equalizerEnabled = false
                            AudiophileAutopilot.setManualOverride(
                                pureDirect = true,
                                dspEnabled = false,
                                preset = StudioDspPreset.REFERENCE_FLAT,
                            )
                            menuExpanded = false
                        },
                    )
                    HorizontalDivider()
                    DspPresetMenuItem(
                        label = stringResource(Res.string.studio_dsp_preset_flat),
                        selected = !isAutoActive && !decision.pureDirect && !decision.dspEnabled,
                        onClick = {
                            Settings.shared.equalizerEnabled = false
                            AudiophileAutopilot.setManualOverride(
                                pureDirect = false,
                                dspEnabled = false,
                                preset = StudioDspPreset.REFERENCE_FLAT,
                            )
                            menuExpanded = false
                        },
                    )
                    DspPresetMenuItem(
                        label = stringResource(Res.string.studio_dsp_preset_vocal),
                        selected = !isAutoActive && decision.dspEnabled && decision.preset == StudioDspPreset.STUDIO_VOCAL_CLARITY,
                        onClick = {
                            Settings.shared.equalizerEnabled = false
                            AudiophileAutopilot.setManualOverride(
                                pureDirect = false,
                                dspEnabled = true,
                                preset = StudioDspPreset.STUDIO_VOCAL_CLARITY,
                            )
                            menuExpanded = false
                        },
                    )
                    DspPresetMenuItem(
                        label = stringResource(Res.string.studio_dsp_preset_bass),
                        selected = !isAutoActive && decision.dspEnabled && decision.preset == StudioDspPreset.DEEP_SUB_BASS,
                        onClick = {
                            Settings.shared.equalizerEnabled = false
                            AudiophileAutopilot.setManualOverride(
                                pureDirect = false,
                                dspEnabled = true,
                                preset = StudioDspPreset.DEEP_SUB_BASS,
                            )
                            menuExpanded = false
                        },
                    )
                    DspPresetMenuItem(
                        label = stringResource(Res.string.studio_dsp_preset_custom),
                        selected = (!isAutoActive || Settings.shared.equalizerEnabled) &&
                            decision.dspEnabled && decision.preset == StudioDspPreset.CUSTOM,
                        onClick = {
                            AudiophileAutopilot.setManualOverride(
                                pureDirect = false,
                                dspEnabled = true,
                                preset = StudioDspPreset.CUSTOM,
                            )
                            menuExpanded = false
                        },
                    )
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text(stringResource(Res.string.autopilot_tune_eq)) },
                        leadingIcon = {
                            Icon(MetrolistIcons.Outlined.Equalizer, contentDescription = null, modifier = Modifier.size(16.dp))
                        },
                        onClick = {
                            menuExpanded = false
                            showMetroEqDialog = true
                        },
                    )
                }
            }

            Surface(
                color =
                    if (crystalClarityActive) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        contentColor.copy(alpha = 0.08f)
                    },
                contentColor =
                    if (crystalClarityActive) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        contentColor.copy(alpha = 0.85f)
                    },
                border =
                    if (crystalClarityActive) {
                        null
                    } else {
                        BorderStroke(0.5.dp, contentColor.copy(alpha = 0.28f))
                    },
                shape = RoundedCornerShape(6.dp),
                modifier =
                    Modifier
                        .semantics { contentDescription = crystalCd }
                        .clickable {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            AudiophileAutopilot.toggleCrystalClarity()
                        },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = crystalHPad, vertical = 3.dp),
                    horizontalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector =
                            if (crystalClarityActive) {
                                MetrolistIcons.Filled.Star
                            } else {
                                MetrolistIcons.Outlined.Star
                            },
                        contentDescription = null,
                        modifier = Modifier.size(11.dp),
                    )
                    Text(
                        text = crystalLabel,
                        style =
                            MaterialTheme.typography.labelSmall.copy(
                                fontSize = 10.sp,
                                fontWeight = if (crystalClarityActive) FontWeight.Bold else FontWeight.SemiBold,
                            ),
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }

    if (showMetroEqDialog) {
        MetroEqDialog(onDismiss = { showMetroEqDialog = false })
    }
}

@Composable
private fun DspPresetMenuItem(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    DropdownMenuItem(
        text = { Text(label) },
        trailingIcon = {
            if (selected) {
                Icon(MetrolistIcons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp))
            }
        },
        onClick = onClick,
    )
}

@Composable
private fun formatTelemetryLabel(
    resource: PlaybackResource?,
    isLossless: Boolean,
    compact: Boolean = false,
): String {
    if (resource == null) return stringResource(Res.string.audio_telemetry_loading)
    val bitrateKbps = resource.bitrate?.takeIf { it > 0 }?.let { if (it > 10_000) it / 1_000 else it }
    if (isLossless) {
        val bits = resource.bitDepth ?: if ((resource.sampleRate ?: 44_100) > 48_000) 24 else 16
        val khz = formatSampleRateKhz(resource.sampleRate ?: 44_100)
        return when {
            compact -> stringResource(Res.string.audio_telemetry_flac_compact, bits, khz)
            bitrateKbps != null && bitrateKbps > 0 -> stringResource(Res.string.audio_telemetry_flac_hires, bits, khz, bitrateKbps)
            else -> stringResource(Res.string.audio_telemetry_flac_short, bits, khz)
        }
    }
    val codec =
        when {
            resource.codecs?.contains("opus", ignoreCase = true) == true -> "OPUS"
            resource.codecs?.contains("mp4a", ignoreCase = true) == true -> "AAC"
            resource.codecs?.contains("aac", ignoreCase = true) == true -> "AAC"
            resource.mimeType?.contains("webm", ignoreCase = true) == true -> "OPUS"
            resource.mimeType?.contains("mp4", ignoreCase = true) == true -> "AAC"
            else -> resource.codecs?.uppercase()?.substringBefore('.')?.ifBlank { null } ?: "AUDIO"
        }
    val itag = resource.itag?.toString()
    return when {
        compact && bitrateKbps != null -> stringResource(Res.string.audio_telemetry_stream_compact, codec, bitrateKbps)
        itag != null && bitrateKbps != null -> stringResource(Res.string.audio_telemetry_stream, codec, itag, bitrateKbps)
        bitrateKbps != null -> stringResource(Res.string.audio_telemetry_codec_bitrate, codec, bitrateKbps)
        else -> stringResource(Res.string.audio_telemetry_codec_only, codec)
    }
}

private fun formatSampleRateKhz(sampleRateHz: Int): String {
    val tenths = (sampleRateHz + 50) / 100
    val whole = tenths / 10
    val frac = tenths % 10
    return if (frac == 0) "$whole" else "$whole.$frac"
}
