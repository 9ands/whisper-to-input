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

package com.example.whispertoinput

import android.text.InputType
import android.view.inputmethod.EditorInfo

internal enum class DictationBlockReason {
    Password,
    Private,
    Unsupported,
}

/** Pure bit-mask policy: no editor text is inspected and no Android objects are instantiated. */
internal object EditorPolicy {
    fun blockReason(inputType: Int, imeOptions: Int): DictationBlockReason? {
        val inputClass = inputType and InputType.TYPE_MASK_CLASS
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        val isPassword = when (inputClass) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
        return when {
            isPassword -> DictationBlockReason.Password
            imeOptions and EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING != 0 -> DictationBlockReason.Private
            inputType == InputType.TYPE_NULL -> DictationBlockReason.Unsupported
            else -> null
        }
    }

    fun isSensitive(inputType: Int, imeOptions: Int): Boolean {
        val reason = blockReason(inputType, imeOptions)
        return reason == DictationBlockReason.Password || reason == DictationBlockReason.Private
    }

    fun allowsDictation(inputType: Int, imeOptions: Int): Boolean =
        blockReason(inputType, imeOptions) == null

    /** Only an explicit idle Enter press may use this action; dictation never invokes it. */
    fun enterAction(imeOptions: Int, actionId: Int = 0, hasActionLabel: Boolean = false): Int? {
        if (imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION != 0) return null
        if (hasActionLabel) return actionId
        return when (val action = imeOptions and EditorInfo.IME_MASK_ACTION) {
            EditorInfo.IME_ACTION_GO,
            EditorInfo.IME_ACTION_SEARCH,
            EditorInfo.IME_ACTION_SEND,
            EditorInfo.IME_ACTION_NEXT,
            EditorInfo.IME_ACTION_DONE,
            EditorInfo.IME_ACTION_PREVIOUS -> action
            else -> null
        }
    }
}
