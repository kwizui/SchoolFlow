package app.schoolflow.digital

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.schoolflow.ui.LocalFlow
import app.schoolflow.ui.LocalHaptics
import app.schoolflow.ui.springClickable
import kotlinx.coroutines.launch

/**
 * Pure timestamp-based helper for delayed ЦДЗ submission ("отлега").
 * Supports independent Minutes (00..99) and Seconds (00..59) editing with zero background loops.
 */
object DelayedSubmitTimer {
    const val MAX_DURATION_SECONDS = 99 * 60 + 59

    fun normalizePart(raw: String, maxLen: Int = 2): String =
        raw.filter { it in '0'..'9' }.take(maxLen)

    fun padTwoDigits(raw: String): String {
        val clean = normalizePart(raw)
        if (clean.isEmpty()) return "00"
        return clean.padStart(2, '0')
    }

    fun isSecondsOutOfRange(secondsRaw: String): Boolean {
        val clean = normalizePart(secondsRaw)
        if (clean.isEmpty()) return false
        return (clean.toIntOrNull() ?: 0) > 59
    }

    fun partsToDurationSeconds(minutesRaw: String, secondsRaw: String): Int {
        val mins = (normalizePart(minutesRaw).toIntOrNull() ?: 0).coerceIn(0, 99)
        val secs = (normalizePart(secondsRaw).toIntOrNull() ?: 0).coerceIn(0, 59)
        return (mins * 60 + secs).coerceIn(0, MAX_DURATION_SECONDS)
    }

    fun durationSecondsToMinutesPart(seconds: Int): String =
        "%02d".format((seconds.coerceIn(0, MAX_DURATION_SECONDS)) / 60)

    fun durationSecondsToSecondsPart(seconds: Int): String =
        "%02d".format((seconds.coerceIn(0, MAX_DURATION_SECONDS)) % 60)

    // Backward-compatible helpers kept for existing callers/tests
    fun extractDigits(raw: String): String =
        raw.filter { it in '0'..'9' }.takeLast(4).trimStart('0')

    fun formatMmSs(digits: String): String {
        val padded = digits.filter { it in '0'..'9' }.takeLast(4).padStart(4, '0')
        return "${padded.substring(0, 2)}:${padded.substring(2, 4)}"
    }

    fun hasInvalidSeconds(digits: String): Boolean {
        val padded = digits.filter { it in '0'..'9' }.takeLast(4).padStart(4, '0')
        return (padded.substring(2, 4).toIntOrNull() ?: 0) > 59
    }

    fun digitsToDurationSeconds(digits: String): Int {
        val padded = digits.filter { it in '0'..'9' }.takeLast(4).padStart(4, '0')
        val mins = (padded.substring(0, 2).toIntOrNull() ?: 0).coerceIn(0, 99)
        val secs = (padded.substring(2, 4).toIntOrNull() ?: 0).coerceIn(0, 59)
        return (mins * 60 + secs).coerceIn(0, MAX_DURATION_SECONDS)
    }

    fun durationSecondsToDigits(seconds: Int): String {
        val safe = seconds.coerceIn(0, MAX_DURATION_SECONDS)
        if (safe == 0) return ""
        return "%02d%02d".format(safe / 60, safe % 60).trimStart('0')
    }

    fun remainingMillis(readyAtEpochMs: Long?, nowEpochMs: Long = System.currentTimeMillis()): Long {
        if (readyAtEpochMs == null || readyAtEpochMs <= 0L) return 0L
        return (readyAtEpochMs - nowEpochMs).coerceAtLeast(0L)
    }

    fun isReady(readyAtEpochMs: Long?, nowEpochMs: Long = System.currentTimeMillis()): Boolean =
        remainingMillis(readyAtEpochMs, nowEpochMs) <= 0L

    fun formatRemainingMillis(remainingMs: Long): String {
        val totalSeconds = ((remainingMs.coerceAtLeast(0L) + 999L) / 1000L).toInt()
        return "%02d:%02d".format(totalSeconds / 60, totalSeconds % 60)
    }

    fun sanitizeUserMessage(raw: String?, fallback: String): String {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return fallback
        val lower = text.lowercase()
        val technicalMarkers = listOf(
            "http", "json", "exception", "java.", "kotlin.", "stacktrace", "traceback",
            "endpoint", "v1beta", "/v1/", "eperm", "profile_tier_locked", "api key",
            "bearer ", "authorization", "schema", "cursor", "nullpointer", "illegalstate",
            "401", "403", "404", "429", "500", "502", "503", "504", "gemini", "oauth", "websocket",
            "attemptid", "materialid", "homeworkid", "context/", "registration=", "webrtc", "ice", "turn", "stun"
        )
        return if (technicalMarkers.any { it in lower }) fallback else text.take(200)
    }
}

/**
 * Pure AMOLED `#000000` bottom sheet with two independent editable fields (`00 : 00`):
 * left = Минуты (00..99), right = Секунды (00..59). Editing one never affects the other.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DelayedSubmitSheet(
    initialDurationSeconds: Int = 0,
    onSetDelay: (Int) -> Unit,
    onWithoutDelay: () -> Unit,
    dismiss: () -> Unit
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val scope = rememberCoroutineScope()
    val minutesFocus = remember { FocusRequester() }
    val secondsFocus = remember { FocusRequester() }
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true
    )

    var minutesRaw by rememberSaveable {
        mutableStateOf(DelayedSubmitTimer.durationSecondsToMinutesPart(initialDurationSeconds))
    }
    var secondsRaw by rememberSaveable {
        mutableStateOf(DelayedSubmitTimer.durationSecondsToSecondsPart(initialDurationSeconds))
    }
    var activeField by rememberSaveable { mutableIntStateOf(0) } // 0 = none, 1 = minutes, 2 = seconds

    val invalidSeconds = DelayedSubmitTimer.isSecondsOutOfRange(secondsRaw)
    val durationSeconds = DelayedSubmitTimer.partsToDurationSeconds(minutesRaw, secondsRaw)
    val canConfirm = durationSeconds > 0 && !invalidSeconds

    val closeAnimated: (() -> Unit) -> Unit = { after ->
        scope.launch {
            runCatching { sheetState.hide() }
            after()
        }
    }

    ModalBottomSheet(
        onDismissRequest = dismiss,
        sheetState = sheetState,
        containerColor = Color(0xFF000000),
        contentColor = Color.White,
        tonalElevation = 0.dp,
        scrimColor = Color.Black.copy(alpha = 0.72f),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        sheetMaxWidth = 560.dp,
        dragHandle = null,
        contentWindowInsets = { WindowInsets(0, 0, 0, 0) }
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF000000))
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = 24.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                Modifier
                    .size(36.dp, 4.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF2C2C2E))
            )
            Spacer(Modifier.height(22.dp))

            Text(
                text = "Установить отлегу?",
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(Modifier.height(10.dp))
            Text(
                text = "Отлега позволяет выбрать время, через которое решённое ЦДЗ будет готово к отправке, чтобы прохождение ЦДЗ выглядело более легитимно.",
                style = MaterialTheme.typography.bodyMedium,
                color = Color(0xFFA0A0A6),
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )

            Spacer(Modifier.height(26.dp))

            // Compact rectangular AMOLED input plate with moderate corners (no pill/oval shape)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0xFF0D0D10))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                IndependentTimeUnitField(
                    value = minutesRaw,
                    label = "Минуты",
                    semanticsLabel = "Минуты",
                    isActive = activeField == 1,
                    isError = false,
                    focusRequester = minutesFocus,
                    imeAction = ImeAction.Next,
                    onFocusChanged = { focused ->
                        if (focused) {
                            activeField = 1
                            haptics.select()
                        } else if (activeField == 1) {
                            minutesRaw = DelayedSubmitTimer.padTwoDigits(minutesRaw)
                            activeField = 0
                        }
                    },
                    onValueChange = { incoming ->
                        val next = DelayedSubmitTimer.normalizePart(incoming)
                        if (next != minutesRaw) {
                            minutesRaw = next
                        }
                    },
                    modifier = Modifier.weight(1f)
                )

                Text(
                    text = ":",
                    style = TextStyle(
                        fontSize = 36.sp,
                        lineHeight = 42.sp,
                        fontWeight = FontWeight.Light,
                        color = Color(0xFF636366),
                        textAlign = TextAlign.Center
                    ),
                    modifier = Modifier.padding(horizontal = 8.dp).padding(bottom = 16.dp)
                )

                IndependentTimeUnitField(
                    value = secondsRaw,
                    label = "Секунды",
                    semanticsLabel = "Секунды",
                    isActive = activeField == 2,
                    isError = invalidSeconds,
                    focusRequester = secondsFocus,
                    imeAction = ImeAction.Done,
                    onFocusChanged = { focused ->
                        if (focused) {
                            activeField = 2
                            haptics.select()
                        } else if (activeField == 2) {
                            secondsRaw = if (DelayedSubmitTimer.isSecondsOutOfRange(secondsRaw)) "59"
                            else DelayedSubmitTimer.padTwoDigits(secondsRaw)
                            activeField = 0
                        }
                    },
                    onValueChange = { incoming ->
                        val next = DelayedSubmitTimer.normalizePart(incoming)
                        if (next != secondsRaw) {
                            secondsRaw = next
                        }
                    },
                    modifier = Modifier.weight(1f)
                )
            }

            AnimatedVisibility(
                visible = invalidSeconds,
                enter = fadeIn(tween(160)) + expandVertically(tween(160)),
                exit = fadeOut(tween(120)) + shrinkVertically(tween(140))
            ) {
                Text(
                    text = "Секунды должны быть от 00 до 59",
                    style = MaterialTheme.typography.labelMedium,
                    color = c.amber,
                    modifier = Modifier.padding(top = 10.dp)
                )
            }

            Spacer(Modifier.height(26.dp))

            val primaryBg by animateColorAsState(
                targetValue = if (canConfirm) Color.White else Color(0xFF1A1A1D),
                animationSpec = tween(160),
                label = "delay_btn_bg"
            )
            val primaryFg by animateColorAsState(
                targetValue = if (canConfirm) Color.Black else Color(0xFF636366),
                animationSpec = tween(160),
                label = "delay_btn_fg"
            )

            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(primaryBg)
                        .then(
                            if (canConfirm) Modifier.springClickable(pressedScale = 0.97f) {
                                haptics.confirm()
                                val finalMinutes = DelayedSubmitTimer.padTwoDigits(minutesRaw)
                                val finalSeconds = DelayedSubmitTimer.padTwoDigits(secondsRaw)
                                minutesRaw = finalMinutes
                                secondsRaw = finalSeconds
                                val sec = DelayedSubmitTimer.partsToDurationSeconds(finalMinutes, finalSeconds)
                                closeAnimated { onSetDelay(sec) }
                            } else Modifier
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Установить отлегу",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = primaryFg
                    )
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color(0xFF000000))
                        .springClickable(pressedScale = 0.97f) {
                            haptics.tap()
                            closeAnimated { onWithoutDelay() }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "Без отлеги",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xFFA0A0A6)
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
        }
    }
}

@Composable
private fun IndependentTimeUnitField(
    value: String,
    label: String,
    semanticsLabel: String,
    isActive: Boolean,
    isError: Boolean,
    focusRequester: FocusRequester,
    imeAction: ImeAction,
    onFocusChanged: (Boolean) -> Unit,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val c = LocalFlow.current
    val haptics = LocalHaptics.current
    val containerBg by animateColorAsState(
        targetValue = if (isActive) Color(0xFF17171C) else Color(0xFF0D0D10),
        animationSpec = tween(160),
        label = "unit_bg"
    )
    val textColor by animateColorAsState(
        targetValue = when {
            isError -> c.amber
            isActive -> c.accent
            value.isBlank() || value == "00" -> Color(0xFF8E8E93)
            else -> Color.White
        },
        animationSpec = tween(160),
        label = "unit_fg"
    )
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(containerBg)
            .springClickable(pressedScale = 0.98f) {
                haptics.select()
                runCatching { focusRequester.requestFocus() }
            }
            .padding(vertical = 8.dp, horizontal = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            cursorBrush = SolidColor(c.accent),
            textStyle = TextStyle(
                fontSize = 38.sp,
                lineHeight = 44.sp,
                fontWeight = FontWeight.Light,
                fontFeatureSettings = "tnum",
                letterSpacing = 1.sp,
                textAlign = TextAlign.Center,
                color = textColor
            ),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Number,
                imeAction = imeAction
            ),
            decorationBox = { inner ->
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    if (value.isEmpty()) {
                        Text(
                            text = "00",
                            style = TextStyle(
                                fontSize = 38.sp,
                                lineHeight = 44.sp,
                                fontWeight = FontWeight.Light,
                                fontFeatureSettings = "tnum",
                                letterSpacing = 1.sp,
                                textAlign = TextAlign.Center,
                                color = Color(0xFF48484A)
                            )
                        )
                    }
                    inner()
                }
            },
            modifier = Modifier
                .fillMaxWidth()
                .focusRequester(focusRequester)
                .onFocusChanged { onFocusChanged(it.isFocused) }
                .semantics { contentDescription = semanticsLabel }
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = if (isActive) c.accent else Color(0xFF707075),
            textAlign = TextAlign.Center
        )
    }
}
