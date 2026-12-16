/*
 * This file is part of Whisper To Input, see <https://github.com/j3soon/whisper-to-input>.
 *
 * Copyright (c) 2023-2025 Yan-Bin Diau, Johnson Sun
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful, but
 * WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 */

package com.example.whispertoinput.keyboard

import android.content.res.ColorStateList
import android.util.TypedValue
import androidx.core.content.ContextCompat
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import com.example.whispertoinput.R
import java.util.Locale
import kotlin.math.log10

/** View-only dictation controller; audio and retry ownership remain in the input service. */
class WhisperKeyboard {
    enum class EndpointStatus {
        Checking, Unavailable, Ready, ReadyFallback, Unverified, UnverifiedFallback;

        val labelRes: Int
            get() = when (this) {
                Checking -> R.string.testing_connection
                Unavailable -> R.string.endpoint_unavailable
                Ready -> R.string.keyboard_ready
                ReadyFallback -> R.string.keyboard_ready_fallback
                Unverified -> R.string.endpoint_unverified
                UnverifiedFallback -> R.string.endpoint_unverified_fallback
            }
    }

    private enum class KeyboardStatus { Idle, Recording, Transcribing }
    private var keyboardStatus = KeyboardStatus.Idle
    private var sensitiveInput = false
    private var sensitiveHintRes: Int = R.string.keyboard_sensitive_hint
    private var endpointDetail: String? = null
    private var endpointStatus = EndpointStatus.Checking
    private var errorMessage: String? = null
    private var errorStatusRes: Int = R.string.keyboard_error
    private var recordingHint: String? = null
    private var transcribingHint: String? = null
    private var onStartRecording: () -> Unit = {}
    private var onCancelRecording: () -> Unit = {}
    private var onStartTranscribing: (String) -> Unit = {}
    private var onCancelTranscribing: () -> Unit = {}
    private var shouldShowRetry: () -> Boolean = { false }
    private var keyboardView: View? = null
    private var buttonMic: ImageButton? = null
    private var buttonEnter: ImageButton? = null
    private var buttonShiftEnter: ImageButton? = null
    private var buttonPeriod: ImageButton? = null
    private var buttonQuestionMark: ImageButton? = null
    private var onRefreshEndpoints: () -> Unit = {}
    private var buttonCancel: ImageButton? = null
    private var buttonSpaceBar: ImageButton? = null
    private var buttonBackspace: BackspaceButton? = null
    private var labelStatus: TextView? = null
    private var labelHint: TextView? = null
    private var waitingIcon: ProgressBar? = null
    private var amplitudeRing: View? = null

    fun setup(
        layoutInflater: LayoutInflater,
        onStartRecording: () -> Unit,
        onCancelRecording: () -> Unit,
        onStartTranscribing: (attachToEnd: String) -> Unit,
        onCancelTranscribing: () -> Unit,
        onButtonBackspace: () -> Unit,
        onEnter: () -> Unit,
        onSpaceBar: () -> Unit,
        onSwitchIme: () -> Unit,
        onOpenSettings: () -> Unit,
        shouldShowRetry: () -> Boolean,
        onShiftEnter: () -> Unit = {},
        onRefreshEndpoints: () -> Unit = {},
        onPeriod: () -> Unit = {},
        onQuestionMark: () -> Unit = {},
    ): View {
        buttonBackspace?.stopRepeating()
        this.onStartRecording = onStartRecording
        this.onCancelRecording = onCancelRecording
        this.onStartTranscribing = onStartTranscribing
        this.onCancelTranscribing = onCancelTranscribing
        this.shouldShowRetry = shouldShowRetry
        this.onRefreshEndpoints = onRefreshEndpoints
        val view = layoutInflater.inflate(R.layout.keyboard_view, null)
        keyboardView = view
        buttonMic = view.findViewById(R.id.btn_mic)
        buttonEnter = view.findViewById(R.id.btn_enter)
        buttonShiftEnter = view.findViewById(R.id.btn_shift_enter)
        buttonShiftEnter?.setOnClickListener {
            if (keyboardStatus == KeyboardStatus.Idle) onShiftEnter()
        }
        buttonPeriod = view.findViewById(R.id.btn_period)
        buttonPeriod?.setOnClickListener {
            if (keyboardStatus == KeyboardStatus.Idle) onPeriod()
        }
        buttonQuestionMark = view.findViewById(R.id.btn_question_mark)
        buttonQuestionMark?.setOnClickListener {
            if (keyboardStatus == KeyboardStatus.Idle) onQuestionMark()
        }
        buttonCancel = view.findViewById(R.id.btn_cancel)
        buttonSpaceBar = view.findViewById(R.id.btn_space_bar)
        buttonBackspace = view.findViewById(R.id.btn_backspace)
        labelStatus = view.findViewById(R.id.label_status)
        labelHint = view.findViewById(R.id.label_hint)
        applyBoundedHeaderTextSizes(view)
        waitingIcon = view.findViewById(R.id.pb_waiting_icon)
        amplitudeRing = view.findViewById(R.id.mic_amplitude_ring)
        buttonMic?.setOnClickListener {
            if (sensitiveInput) return@setOnClickListener
            when (keyboardStatus) {
                KeyboardStatus.Idle -> when {
                    hasPendingRetry() -> retryTranscription()
                    endpointStatus == EndpointStatus.Unavailable -> this.onRefreshEndpoints()
                    else -> tryStartRecording()
                }
                KeyboardStatus.Recording -> tryStartTranscribing("")
                KeyboardStatus.Transcribing -> Unit
            }
        }
        buttonCancel?.setOnClickListener { cancelActiveOperation() }
        buttonSpaceBar?.setOnClickListener {
            if (keyboardStatus == KeyboardStatus.Recording) tryStartTranscribing(" ")
            else if (keyboardStatus == KeyboardStatus.Idle) onSpaceBar()
        }
        buttonEnter?.setOnClickListener {
            if (keyboardStatus == KeyboardStatus.Recording) tryStartTranscribing("\n")
            else if (keyboardStatus == KeyboardStatus.Idle) onEnter()
        }
        buttonBackspace?.setBackspaceCallback(onButtonBackspace)
        view.findViewById<ImageButton>(R.id.btn_settings).setOnClickListener {
            buttonBackspace?.stopRepeating()
            onOpenSettings()
        }
        view.findViewById<ImageButton>(R.id.btn_previous_ime).apply {
            // Returning from voice input is always available. The service opens the picker
            // if Android has no previous keyboard; the next-IME hint does not apply here.
            setOnClickListener {
                buttonBackspace?.stopRepeating()
                onSwitchIme()
            }
        }
        reset()
        return view
    }

    /** Clear any previous-editor error and stop repeating deletion when the IME hides/resets. */
    fun reset() {
        buttonBackspace?.stopRepeating()
        errorMessage = null
        errorStatusRes = R.string.keyboard_error
        recordingHint = null
        transcribingHint = null
        setKeyboardStatus(KeyboardStatus.Idle)
    }

    /** The service must call this before considering auto-record in a new editor. */
    fun setSensitiveInput(sensitive: Boolean, hintRes: Int = R.string.keyboard_sensitive_hint) {
        sensitiveInput = sensitive
        sensitiveHintRes = if (sensitive) hintRes else R.string.keyboard_sensitive_hint
        if (sensitive) {
            cancelActiveOperation()
            errorMessage = null
            errorStatusRes = R.string.keyboard_error
            buttonBackspace?.stopRepeating()
        }
        render()
    }

    /** Accepts a sanitized, user-facing message, never a raw server body or exception. */
    fun showError(message: String, statusRes: Int = R.string.keyboard_error) {
        recordingHint = null
        transcribingHint = null
        if (sensitiveInput) {
            errorMessage = null
            errorStatusRes = R.string.keyboard_error
            setKeyboardStatus(KeyboardStatus.Idle)
            return
        }
        errorStatusRes = statusRes
        errorMessage = message.take(180).ifBlank {
            keyboardView?.context?.getString(R.string.keyboard_error).orEmpty()
        }
        setKeyboardStatus(KeyboardStatus.Idle)
    }

    fun setRecordingHint(hint: String?) {
        if (recordingHint == hint) return
        recordingHint = hint
        if (keyboardStatus == KeyboardStatus.Recording) render()
    }

    fun setTranscribingHint(hint: String?) {
        if (transcribingHint == hint) return
        transcribingHint = hint
        if (keyboardStatus == KeyboardStatus.Transcribing) render()
    }

    /** Transitions the view to transcribing when the service drains queued chunks without a tap. */
    fun showTranscribing(hint: String? = null) {
        if (sensitiveInput) return
        errorMessage = null
        errorStatusRes = R.string.keyboard_error
        recordingHint = null
        transcribingHint = hint
        keyboardStatus = KeyboardStatus.Transcribing
        render()
    }

    fun setShowShiftEnter(show: Boolean) {
        buttonShiftEnter?.visibility = if (show) View.VISIBLE else View.GONE
    }

    fun setShowPunctuationKeys(show: Boolean) {
        val visibility = if (show) View.VISIBLE else View.GONE
        buttonPeriod?.visibility = visibility
        buttonQuestionMark?.visibility = visibility
    }

    fun setEndpointStatus(status: EndpointStatus, detail: String? = null) {
        val visibleDetail = detail.takeIf { status == EndpointStatus.Unavailable }
        val clearNonRetryError = (status == EndpointStatus.Unavailable || status == EndpointStatus.Checking) &&
            !hasPendingRetry() && errorMessage != null
        if (endpointStatus == status && endpointDetail == visibleDetail && !clearNonRetryError) return
        if (clearNonRetryError) {
            errorMessage = null
            errorStatusRes = R.string.keyboard_error
        }
        endpointStatus = status
        endpointDetail = visibleDetail
        render()
    }

    fun updateMicrophoneAmplitude(amplitude: Int) {
        if (keyboardStatus != KeyboardStatus.Recording || sensitiveInput) return
        val level = ((log10(amplitude.coerceIn(10, 25000).toFloat()) - 1f) / 3.398f).coerceIn(0f, 1f)
        amplitudeRing?.apply {
            animate().cancel()
            alpha = 0.15f + 0.65f * level
            scaleX = 0.88f + 0.12f * level
            scaleY = scaleX
            animate().alpha(0.15f).setDuration(300L).start()
        }
    }

    fun tryStartRecording() {
        if (keyboardView == null || sensitiveInput || hasPendingRetry() || keyboardStatus != KeyboardStatus.Idle ||
            endpointStatus == EndpointStatus.Unavailable || endpointStatus == EndpointStatus.Checking) return
        errorMessage = null
        errorStatusRes = R.string.keyboard_error
        setKeyboardStatus(KeyboardStatus.Recording)
        onStartRecording()
    }

    fun tryStartTranscribing(attachToEnd: String) {
        if (sensitiveInput || keyboardStatus != KeyboardStatus.Recording) return
        setKeyboardStatus(KeyboardStatus.Transcribing)
        onStartTranscribing(attachToEnd)
    }

    private fun hasPendingRetry(): Boolean =
        !sensitiveInput && keyboardStatus == KeyboardStatus.Idle && errorMessage != null && shouldShowRetry()

    private fun retryTranscription() {
        if (!hasPendingRetry()) return
        errorMessage = null
        errorStatusRes = R.string.keyboard_error
        setKeyboardStatus(KeyboardStatus.Transcribing)
        onStartTranscribing("")
    }

    private fun cancelActiveOperation() {
        val pendingRetry = hasPendingRetry()
        val previous = keyboardStatus
        errorMessage = null
        errorStatusRes = R.string.keyboard_error
        setKeyboardStatus(KeyboardStatus.Idle)
        when (previous) {
            KeyboardStatus.Recording -> onCancelRecording()
            KeyboardStatus.Transcribing -> onCancelTranscribing()
            KeyboardStatus.Idle -> if (pendingRetry) onCancelTranscribing()
        }
    }

    private fun setKeyboardStatus(status: KeyboardStatus) {
        if (keyboardStatus != status) {
            recordingHint = null
            transcribingHint = null
        }
        keyboardStatus = status
        render()
    }

    private fun render() {
        val view = keyboardView ?: return
        val context = view.context
        val recording = !sensitiveInput && keyboardStatus == KeyboardStatus.Recording
        val transcribing = !sensitiveInput && keyboardStatus == KeyboardStatus.Transcribing
        val active = recording || transcribing
        val pendingRetry = hasPendingRetry()
        val status = when {
            sensitiveInput -> R.string.keyboard_sensitive
            recording -> R.string.recording
            transcribing -> R.string.transcribing
            errorMessage != null -> errorStatusRes
            else -> endpointStatus.labelRes
        }
        val hint = when {
            sensitiveInput -> context.getString(sensitiveHintRes)
            recording -> recordingHint ?: context.getString(R.string.keyboard_recording_hint)
            transcribing -> transcribingHint ?: context.getString(R.string.keyboard_transcribing_hint)
            pendingRetry -> context.getString(R.string.keyboard_retry_hint, formatRetryDetail(errorMessage.orEmpty()))
            errorMessage != null -> errorMessage
            endpointStatus == EndpointStatus.Unavailable -> endpointDetail
                ?: context.getString(R.string.endpoint_unavailable_hint)
            endpointStatus == EndpointStatus.Unverified || endpointStatus == EndpointStatus.UnverifiedFallback ->
                context.getString(R.string.endpoint_unverified_hint)
            endpointStatus == EndpointStatus.Checking -> context.getString(R.string.keyboard_checking_hint)
            else -> context.getString(R.string.keyboard_ready_hint)
        }
        labelStatus?.setText(status)
        labelHint?.text = hint
        val unavailable = !sensitiveInput && !active && !pendingRetry && endpointStatus == EndpointStatus.Unavailable
        val checking = !sensitiveInput && !active && !pendingRetry && endpointStatus == EndpointStatus.Checking
        buttonShiftEnter?.apply {
            isEnabled = !active
            alpha = if (active) 0.38f else 1f
        }
        buttonPeriod?.apply {
            isEnabled = !active
            alpha = if (active) 0.38f else 1f
        }
        buttonQuestionMark?.apply {
            isEnabled = !active
            alpha = if (active) 0.38f else 1f
        }
        buttonMic?.apply {
            backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(context,
                if (unavailable || checking) R.color.endpoint_refresh_background else R.color.app_primary))
            isEnabled = !sensitiveInput && !transcribing && !checking
            alpha = if (sensitiveInput) 0.38f else 1f
            setImageResource(when {
                sensitiveInput -> R.drawable.ic_dictation_mic
                recording -> R.drawable.ic_dictation_stop
                pendingRetry || unavailable || checking -> R.drawable.ic_dictation_retry
                else -> R.drawable.ic_dictation_mic
            })
            imageAlpha = if (transcribing) 0 else 255
            contentDescription = context.getString(when {
                sensitiveInput -> R.string.keyboard_sensitive
                pendingRetry -> R.string.retry_dictation
                unavailable || checking -> R.string.refresh_endpoints
                recording -> R.string.stop_speech_to_text
                transcribing -> R.string.transcribing
                else -> R.string.start_speech_to_text
            })
        }
        waitingIcon?.visibility = if (transcribing) View.VISIBLE else View.GONE
        buttonCancel?.visibility = if ((active || pendingRetry) && !sensitiveInput) View.VISIBLE else View.INVISIBLE
        buttonEnter?.apply {
            isEnabled = !transcribing
            alpha = if (transcribing) 0.38f else 1f
            contentDescription = context.getString(if (recording) R.string.transcribe_enter else R.string.enter_key)
        }
        buttonSpaceBar?.apply {
            isEnabled = !transcribing
            alpha = if (transcribing) 0.38f else 1f
            contentDescription = context.getString(if (recording) R.string.transcribe_space else R.string.desc_space_bar)
        }
        amplitudeRing?.apply {
            if (!recording || sensitiveInput) animate().cancel()
            visibility = if (recording && !sensitiveInput) View.VISIBLE else View.INVISIBLE
            if (!recording) { alpha = 0.15f; scaleX = 1f; scaleY = 1f }
        }
        view.keepScreenOn = active && !sensitiveInput
    }

    private fun applyBoundedHeaderTextSizes(view: View) {
        val boundedScale = boundFontScale(view.resources.configuration.fontScale)
        val density = view.resources.displayMetrics.density
        labelStatus?.setTextSize(TypedValue.COMPLEX_UNIT_PX, STATUS_TEXT_SIZE_SP * boundedScale * density)
        labelHint?.setTextSize(TypedValue.COMPLEX_UNIT_PX, HINT_TEXT_SIZE_SP * boundedScale * density)
    }

    internal companion object {
        const val STATUS_TEXT_SIZE_SP = 16f
        const val HINT_TEXT_SIZE_SP = 12f
        const val MAX_FONT_SCALE = 1.3f

        fun boundFontScale(fontScale: Float): Float =
            if (!fontScale.isFinite() || fontScale <= 0f) 1.0f
            else fontScale.coerceAtMost(MAX_FONT_SCALE)

        fun formatRetryDetail(message: String): String {
            if (message.isEmpty()) return message
            val first = message[0]
            val second = message.getOrNull(1)
            if (!first.isUpperCase() || second?.isUpperCase() == true) return message
            return first.lowercase(Locale.ROOT) + message.substring(1)
        }
    }
}
