package io.github.yuushilabs.sokutei.data

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import kotlinx.coroutines.flow.StateFlow

/**
 * 手動カウンターの状態。Activity スコープで保持するため、画面を戻って
 * バックスタックから破棄されても個数とラベルは消えない。
 * プロセスが再生成されても [SavedStateHandle] から個数とラベルを復元する。
 */
class TallyViewModel(private val savedStateHandle: SavedStateHandle) : ViewModel() {
    val count: StateFlow<Int> = savedStateHandle.getStateFlow(KEY_COUNT, 0)
    val label: StateFlow<String> = savedStateHandle.getStateFlow(KEY_LABEL, "")

    fun increment() {
        savedStateHandle[KEY_COUNT] = count.value + 1
    }

    fun decrement() {
        if (count.value > 0) savedStateHandle[KEY_COUNT] = count.value - 1
    }

    fun reset() {
        savedStateHandle[KEY_COUNT] = 0
    }

    fun setLabel(value: String) {
        savedStateHandle[KEY_LABEL] = value
    }

    private companion object {
        const val KEY_COUNT = "tally_count"
        const val KEY_LABEL = "tally_label"
    }
}
