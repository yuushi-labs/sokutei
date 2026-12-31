package io.github.yuushilabs.sokutei.core

/**
 * 表示用に観測の時系列を平滑化する（直近フレームの中央値）。
 * フレームごとの検出のちらつきを抑えるためのもので、正確さが増すわけではない。
 * 代償として、実際の個数の変化への追従が最大で数フレーム遅れる。
 *
 * 窓には観測を丸ごと保持し、[valueOf] が取り出した個数の中央値に選ばれた
 * フレームの観測をそのまま返す。個数だけを中央値にしてマーカーを別のフレームから
 * 取ると、画面の個数とマーカーが食い違うため（SPEC.md「ライブで数える」）。
 */
class CountSmoother<T>(private val windowSize: Int = 7, private val valueOf: (T) -> Int) {

    init {
        require(windowSize >= 1) { "windowSize must be >= 1" }
    }

    private val window = ArrayDeque<T>()

    /** 新しい観測を追加し、中央値に選ばれたフレームの観測を返す。 */
    fun add(item: T): T {
        window.addLast(item)
        while (window.size > windowSize) window.removeFirst()
        val sorted = window.sortedBy(valueOf)
        return sorted[sorted.size / 2]
    }

    fun reset() {
        window.clear()
    }
}
