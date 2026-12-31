package io.github.yuushilabs.sokutei.data

import java.io.File
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class HistoryViewModelTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun historyFile(): File = File(tmp.root, "history.json")

    private fun recordJson(id: String, valueText: String, timeMillis: Long) =
        """{"id":"$id","kind":"手動","valueText":"$valueText","note":"","timeMillis":$timeMillis}"""

    private fun writeRecords(file: File, vararg records: String) {
        file.writeText(records.joinToString(prefix = "[", postfix = "]"))
    }

    /** 書き込みに時間がかかるよう、履歴を大量に書いたファイルを作る。 */
    private fun writeManyRecords(file: File, count: Int) {
        file.writeText(
            (0 until count).joinToString(prefix = "[", postfix = "]") { i -> recordJson("disk-$i", "${i}件", i.toLong()) },
        )
    }

    /** Activity の破棄で呼ばれる onCleared を、テストから protected の代わりに呼ぶ。 */
    private fun callOnCleared(vm: HistoryViewModel) {
        val method = HistoryViewModel::class.java.getDeclaredMethod("onCleared")
        method.isAccessible = true
        method.invoke(vm)
    }

    @Test
    fun `読み込み失敗中に追加した履歴は再読み込みで読み込んだ履歴の先頭に引き継いで保存する`() = runBlocking {
        val file = historyFile()
        file.writeText("{壊れた履歴")
        val vm = HistoryViewModel(file)
        assertNotNull(vm.loadError.value)

        vm.add("手動", "42件", "あとで足した分")
        assertEquals(listOf("42件"), vm.records.value.map { it.valueText })
        // 読み込みに失敗している間は元のファイルを上書きしない
        assertEquals("{壊れた履歴", file.readText())

        // ファイルが読める状態に直ってから再読み込みする
        writeRecords(file, recordJson("disk-1", "10件", 100L), recordJson("disk-2", "20件", 50L))
        assertTrue(vm.reloadFromDisk())

        assertEquals(listOf("42件", "10件", "20件"), vm.records.value.map { it.valueText })
        assertNull(vm.loadError.value)
        assertNull(vm.saveError.value)
        // 引き継いだ内容がディスクへ保存され、作り直しても残る
        assertEquals(
            listOf("42件", "10件", "20件"),
            HistoryViewModel(file).records.value.map { it.valueText },
        )
    }

    @Test
    fun `再読み込みに失敗しても未保存の追加は残り、元のファイルにも触らない`() = runBlocking {
        val file = historyFile()
        file.writeText("まだ壊れている")
        val vm = HistoryViewModel(file)
        vm.add("手動", "7件", "")

        assertFalse(vm.reloadFromDisk())
        assertEquals(listOf("7件"), vm.records.value.map { it.valueText })
        assertNotNull(vm.loadError.value)
        assertEquals("まだ壊れている", file.readText())
    }

    @Test
    fun `マージは未保存の履歴を先にして同じ id を重複させない`() {
        val unsavedNew = CountRecord("u-2", "手動", "2", "", 20L)
        val shared = CountRecord("u-1", "手動", "1", "", 10L)
        val disk = listOf(shared, CountRecord("d-1", "手動", "9", "", 5L))

        assertEquals(
            listOf("u-2", "u-1", "d-1"),
            mergeRecords(listOf(unsavedNew, shared), disk).map { it.id },
        )
    }

    @Test
    fun `再読み込みで保存できなかったら保存を止めたままにして再読み込みをやり直せる`() = runBlocking {
        val dir = tmp.newFolder("readonly")
        val file = File(dir, "history.json")
        file.writeText("壊れた履歴")
        val vm = HistoryViewModel(file)
        vm.add("手動", "5件", "")

        writeRecords(file, recordJson("disk-1", "10件", 100L))
        dir.setWritable(false)
        try {
            // root などで書き込みを止められない環境では、検証できないテストとしてスキップする
            assumeFalse("書き込みを禁止できない環境ではスキップ", dir.canWrite())

            assertFalse(vm.reloadFromDisk())
            // 未保存の追加は画面に残り、読み込みエラーも消えない
            assertEquals(listOf("5件"), vm.records.value.map { it.valueText })
            assertNotNull(vm.loadError.value)
            assertNull(vm.saveError.value)
            // 失敗中は追加してもディスクの元ファイルを上書きしない
            vm.add("手動", "6件", "")
            assertEquals("[${recordJson("disk-1", "10件", 100L)}]", file.readText())
        } finally {
            dir.setWritable(true)
        }

        // 書き込めるようになったら、再読み込みで未保存分を引き継いで保存できる
        assertTrue(vm.reloadFromDisk())
        assertEquals(listOf("6件", "5件", "10件"), vm.records.value.map { it.valueText })
        assertNull(vm.loadError.value)
    }

    @Test
    fun `再読み込みの保存待ち中にキャンセルされても、保存失敗なら一覧の値を元に戻す`() = runBlocking {
        val dir = tmp.newFolder("readonly-update")
        val file = File(dir, "history.json")
        writeRecords(file, recordJson("r-1", "10件", 100L))
        val vm = HistoryViewModel(file)
        dir.setWritable(false)
        try {
            assumeFalse("書き込みを禁止できない環境ではスキップ", dir.canWrite())

            val job = launch(start = CoroutineStart.UNDISPATCHED) {
                vm.update("r-1", "99件", "直したメモ")
            }
            // 保存の待ち合わせ中に画面が破棄された（呼び出し元がキャンセルされた）場合
            job.cancel()
            job.join()

            // 保存できていない訂正は確定させず、一覧の値も元に戻す
            assertEquals(listOf("10件"), vm.records.value.map { it.valueText })
            assertEquals(listOf(""), vm.records.value.map { it.note })
            assertNotNull(vm.saveError.value)
        } finally {
            dir.setWritable(true)
        }
    }

    @Test
    fun `再読み込みの保存待ち中に行った追加は、ViewModel がクリアされても保存される`() = runBlocking {
        val file = historyFile()
        file.writeText("{壊れた履歴")
        val vm = HistoryViewModel(file)
        vm.add("手動", "5件", "")
        // 再読み込みの書き込みが進んでいる間に、画面から追加が起きるようある程度の件数を入れる
        writeManyRecords(file, 20000)

        val reload = async(start = CoroutineStart.UNDISPATCHED) { vm.reloadFromDisk() }
        assertFalse("再読み込みが保存待ちの間に追加する", reload.isCompleted)
        vm.add("手動", "6件", "待機中に足した分")
        // 画面（Activity）が終了して ViewModel がクリアされる
        callOnCleared(vm)

        assertTrue(reload.await())
        val expected = listOf("6件", "5件") + (0 until 20000).map { "${it}件" }
        assertEquals(expected, HistoryViewModel(file).records.value.map { it.valueText })
    }

    @Test
    fun `再読み込みの実行中に重ねて呼ばれても二重に開始しない`() = runBlocking {
        val file = historyFile()
        file.writeText("{壊れた履歴")
        val vm = HistoryViewModel(file)
        vm.add("手動", "5件", "")
        writeManyRecords(file, 20000)

        val first = async(start = CoroutineStart.UNDISPATCHED) { vm.reloadFromDisk() }
        assertTrue(vm.reloading.value)
        // 実行中にもう一度呼ばれても開始されず、すぐ false を返す
        assertFalse(vm.reloadFromDisk())
        assertTrue(first.await())
        assertFalse(vm.reloading.value)
        // 完了すれば、次は普通に再読み込みできる
        assertTrue(vm.reloadFromDisk())
    }
}
