package io.github.yuushilabs.sokutei.data

import androidx.lifecycle.SavedStateHandle
import org.junit.Assert.assertEquals
import org.junit.Test

class TallyViewModelTest {

    @Test
    fun `SavedStateHandle に保存された個数とラベルを復元する`() {
        // プロセス再生成後に Android が復元した状態を想定した SavedStateHandle
        val handle = SavedStateHandle(mapOf("tally_count" to 37, "tally_label" to "りんご"))
        val vm = TallyViewModel(handle)

        assertEquals(37, vm.count.value)
        assertEquals("りんご", vm.label.value)
    }

    @Test
    fun `個数とラベルの変更が SavedStateHandle に反映される`() {
        val handle = SavedStateHandle()
        val vm = TallyViewModel(handle)

        vm.increment()
        vm.increment()
        vm.increment()
        vm.decrement()
        assertEquals(2, vm.count.value)
        assertEquals(2, handle.get<Int>("tally_count"))

        vm.setLabel("みかん")
        assertEquals("みかん", vm.label.value)
        assertEquals("みかん", handle.get<String>("tally_label"))

        vm.reset()
        assertEquals(0, vm.count.value)
        assertEquals(0, handle.get<Int>("tally_count"))
    }

    @Test
    fun `0 のときは減らさない`() {
        val vm = TallyViewModel(SavedStateHandle())
        vm.decrement()
        assertEquals(0, vm.count.value)
    }
}
