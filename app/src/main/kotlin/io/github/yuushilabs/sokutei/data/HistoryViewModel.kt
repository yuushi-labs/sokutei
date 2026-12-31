package io.github.yuushilabs.sokutei.data

import android.content.Context
import androidx.lifecycle.ViewModel
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.Executors
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** 数えた結果1件。アプリ内部ストレージに JSON で永続化する（SPEC.md の履歴の節）。 */
data class CountRecord(
    val id: String,
    val kind: String,
    val valueText: String,
    val note: String,
    val timeMillis: Long,
)

/**
 * 履歴を1つの JSON ファイル（[file]）に保存し、一覧の状態を持つ。
 * Android の Framework に依存しないので、ユニットテストからは一時ファイルを渡して直接使える。
 */
class HistoryViewModel(private val file: File) : ViewModel() {

    // 保存は1スレッドに直列化し、連続した変更でも書く順序が入れ替わらないようにする。
    // viewModelScope は onCleared でキャンセルされ、未開始の保存が実行されずに失われるため、
    // 保存は ViewModel のライフサイクルから独立した scope で行い、onCleared で完了を待つ
    private val ioDispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    private val persistScope = CoroutineScope(SupervisorJob() + ioDispatcher)
    private var lastPersist: Deferred<Boolean>? = null

    // 読み込みは生成時に同期で行う。小さいファイル（履歴数百件でも数十KB）であり、
    // 非同期にすると「読み込み完了前の追加」が保存で上書きされる競合が起きるため
    private val initialLoad = load()
    private val _records = MutableStateFlow<List<CountRecord>>(initialLoad.records)
    val records: StateFlow<List<CountRecord>> = _records

    // 読み込みに失敗したときのメッセージ。null なら読み込めているか、ファイルがない
    private val _loadError = MutableStateFlow(initialLoad.error)
    val loadError: StateFlow<String?> = _loadError

    // 読み込めていない既存の history.json を空の履歴で上書きしないよう、
    // 再読み込みで回復するまでは保存を止める
    private var loadFailed = initialLoad.error != null

    // 保存に失敗したときのメッセージ。最後に試みた保存が成功していれば null
    private val _saveError = MutableStateFlow<String?>(null)
    val saveError: StateFlow<String?> = _saveError

    fun add(kind: String, valueText: String, note: String) {
        val record = CountRecord(
            id = UUID.randomUUID().toString(),
            kind = kind,
            valueText = valueText,
            note = note,
            timeMillis = System.currentTimeMillis(),
        )
        _records.value = listOf(record) + _records.value
        persist()
    }

    fun remove(id: String) {
        _records.value = _records.value.filterNot { it.id == id }
        persist()
    }

    /**
     * 履歴1件を訂正する。保存が終わるまで待ち、保存できたら true を返す。
     * 保存に失敗したら一覧の値も元に戻して false を返すので、画面側は訂正ダイアログを
     * 閉じずに内容を残したまま再試行できる。キャンセルすれば訂正は確定しない。
     */
    suspend fun update(id: String, valueText: String, note: String): Boolean {
        val previous = _records.value.firstOrNull { it.id == id } ?: return false
        _records.value = _records.value.map {
            if (it.id == id) it.copy(valueText = valueText, note = note) else it
        }
        val saved = persist().await()
        if (!saved) {
            // 保存できなかった訂正を一覧に残したままにすると、キャンセル後も次の保存で
            // 確定してしまうため、元の値に戻す（訂正内容はダイアログ側が保持する）
            _records.value = _records.value.map {
                if (it.id == id) it.copy(valueText = previous.valueText, note = previous.note) else it
            }
        }
        return saved
    }

    fun clear() {
        _records.value = emptyList()
        persist()
    }

    /** 失敗した保存を、いま表示している履歴の内容でやり直す。 */
    fun retrySave() {
        persist()
    }

    /**
     * 読み込みに失敗した履歴をディスクから読み直す。
     *
     * 読み込みに失敗している間に各画面から追加された未保存の履歴は、読み込んだ履歴の
     * 新しい順の先頭に引き継いで（同じ id は重複させずに）マージする。マージした内容を
     * 保存できたら一覧を差し替えて保存を再開し、true を返す。保存できなかったときは
     * 元のファイルを守るため保存を止めたままにして、再読み込みをやり直せるようにする。
     */
    suspend fun reloadFromDisk(): Boolean = withContext(NonCancellable) {
        val outcome = load()
        if (outcome.error != null) {
            _loadError.value = outcome.error
            return@withContext false
        }
        val merged = mergeRecords(_records.value, outcome.records)
        if (!persistSnapshot(merged).await()) {
            // 読み込みは回復したが、引き継ぐ履歴を保存できなかった。元のファイルを
            // 上書きしないよう再読み込みで回復するまでは保存を止めたままにする
            _saveError.value = null
            _loadError.value = RELOAD_SAVE_ERROR_MESSAGE
            return@withContext false
        }
        loadFailed = false
        _loadError.value = null
        // 保存を待つ間に追加・削除された履歴も反映する（保存した内容と違えば書き直す）
        val latest = mergeRecords(_records.value, outcome.records)
        _records.value = latest
        if (latest != merged) persist()
        true
    }

    override fun onCleared() {
        // 受理済みの変更はクリア後も書き終えてからスレッドを閉じる
        val pending = lastPersist
        if (pending != null && !pending.isCompleted) {
            runBlocking { pending.join() }
        }
        persistScope.cancel()
        ioDispatcher.close()
    }

    private fun persist(): Deferred<Boolean> {
        if (loadFailed) {
            // 読み込めていない履歴ファイルは上書きしない（再読み込みで回復するまで保存しない）
            return CompletableDeferred(false)
        }
        return persistSnapshot(_records.value)
    }

    private fun persistSnapshot(snapshot: List<CountRecord>): Deferred<Boolean> {
        val job = persistScope.async {
            val saved = runCatching { writeAtomically(snapshot) }.isSuccess
            _saveError.value = if (saved) null else SAVE_ERROR_MESSAGE
            saved
        }
        lastPersist = job
        return job
    }

    /**
     * 履歴ファイルを原子的に置き換える。同じディレクトリ（同じファイルシステム）の
     * 一時ファイルに書き切ってから rename で置換する。書き込みや置換に失敗しても、
     * 既存の正常な history.json は壊れずに残る（一時ファイルだけを消す）。
     */
    private fun writeAtomically(records: List<CountRecord>) {
        val json = encode(records)
        val dir = file.parentFile ?: throw IOException("履歴ファイルの親ディレクトリがありません")
        val tmp = File.createTempFile(HISTORY_FILE_NAME, ".tmp", dir)
        try {
            FileOutputStream(tmp).use { out ->
                out.write(json.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            Files.move(
                tmp.toPath(),
                file.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun encode(records: List<CountRecord>): String {
        val array = JSONArray()
        for (record in records) {
            array.put(
                JSONObject()
                    .put("id", record.id)
                    .put("kind", record.kind)
                    .put("valueText", record.valueText)
                    .put("note", record.note)
                    .put("timeMillis", record.timeMillis),
            )
        }
        return array.toString()
    }

    private data class LoadOutcome(val records: List<CountRecord>, val error: String?)

    private fun load(): LoadOutcome {
        if (!file.isFile) return LoadOutcome(emptyList(), null)
        return runCatching {
            val array = JSONArray(file.readText())
            val loaded = mutableListOf<CountRecord>()
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                loaded.add(
                    CountRecord(
                        id = obj.getString("id"),
                        kind = obj.getString("kind"),
                        valueText = obj.getString("valueText"),
                        note = obj.optString("note"),
                        timeMillis = obj.getLong("timeMillis"),
                    ),
                )
            }
            loaded
        }.fold(
            onSuccess = { LoadOutcome(it, null) },
            // 読み込めない（壊れているかもしれない）ファイルを、空の履歴で上書きしない
            onFailure = { LoadOutcome(emptyList(), LOAD_ERROR_MESSAGE) },
        )
    }

    companion object {
        const val HISTORY_FILE_NAME = "history.json"
        private const val SAVE_ERROR_MESSAGE = "履歴を保存できませんでした。空き容量を確認して、再試行してください。"
        private const val LOAD_ERROR_MESSAGE = "履歴を読み込めませんでした。元のファイルを上書きしないよう、保存を止めています。"
        private const val RELOAD_SAVE_ERROR_MESSAGE =
            "履歴を読み込めましたが、保存できませんでした。空き容量を確認して、もう一度「再読み込み」を押してください。"

        fun create(context: Context): HistoryViewModel =
            HistoryViewModel(File(context.applicationContext.filesDir, HISTORY_FILE_NAME))
    }
}

/**
 * 未保存の履歴（先頭が新しい）を先に並べ、読み込んだ履歴のうち同じ id でないものを後ろに続ける。
 */
internal fun mergeRecords(unsaved: List<CountRecord>, loaded: List<CountRecord>): List<CountRecord> {
    val seen = unsaved.mapTo(HashSet()) { it.id }
    return unsaved + loaded.filterNot { it.id in seen }
}
