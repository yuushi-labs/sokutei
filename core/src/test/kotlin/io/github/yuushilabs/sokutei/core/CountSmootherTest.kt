package io.github.yuushilabs.sokutei.core

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class CountSmootherTest {

    @Test
    fun `単発の外れ値は中央値で抑えられる`() {
        val s = CountSmoother<Int>(windowSize = 5) { it }
        assertEquals(3, s.add(3))
        assertEquals(3, s.add(3))
        assertEquals(3, s.add(9)) // [3,3,9] の中央値
        assertEquals(3, s.add(3))
        assertEquals(3, s.add(9)) // [3,3,9,3,9] の中央値
    }

    @Test
    fun `持続する変化には追従する`() {
        val s = CountSmoother<Int>(windowSize = 3) { it }
        s.add(2)
        s.add(2)
        assertEquals(2, s.add(5)) // [2,2,5]
        assertEquals(5, s.add(5)) // [2,5,5]
        assertEquals(5, s.add(5))
    }

    @Test
    fun `リセット後は次の値がそのまま返る`() {
        val s = CountSmoother<Int>(windowSize = 5) { it }
        s.add(4)
        s.add(4)
        s.reset()
        assertEquals(7, s.add(7))
    }

    @Test
    fun `中央値に選ばれたフレームの観測を個数とマーカーの組のまま返す`() {
        // 1フレーム分の観測を個数とマーカー（フレーム名で代用）の組にして、
        // 表示される個数とマーカーが必ず同じフレームのものになることを確かめる
        data class Frame(val count: Int, val marker: String)
        val s = CountSmoother<Frame>(windowSize = 3) { it.count }

        assertEquals(Frame(3, "a"), s.add(Frame(3, "a")))
        assertEquals(Frame(3, "b"), s.add(Frame(3, "b"))) // [3,3] の2要素なら後ろ（窓の2つ目）が選ばれる

        // 3個が2フレーム続いたあとに1個になっても、中央値は 3個のフレーム。
        // マーカーも 3個だったフレームのもので、1個のフレームのマーカーと混ざらない
        val shown = s.add(Frame(1, "c")) // [3,3,1] → 中央値 3
        assertEquals(3, shown.count)
        assertEquals("a", shown.marker)

        // 中央値が 1個のフレームに移ったら、マーカーもそのフレームのものになる
        val next = s.add(Frame(1, "d")) // [3,1,1] → 中央値 1（同値のうち2番目のフレーム）
        assertEquals(1, next.count)
        assertEquals("d", next.marker)
    }
}
