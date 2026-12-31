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
import java.util.concurrent.atomic.AtomicBoolean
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
    // 再読み込みで回復するまでは保存を止める。persistLock の中で読み書きする
    private var loadFailed = initialLoad.error != null

    // 履歴の変更と保存の予約を、再読み込みの切り替えと競合しないよう直列化する
    private val persistLock = Any()

    // 再読み込みの実行中かどうか。画面の状態ではなく ViewModel 側で持ち、重ねて開始しない
    private val reloadInProgress = AtomicBoolean(false)
    private val _reloading = MutableStateFlow(false)
    val reloading: StateFlow<Boolean> = _reloading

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
        synchronized(persistLock) {
            _records.value = listOf(record) + _records.value
            persist()
        }
    }

    fun remove(id: String) {
        synchronized(persistLock) {
            _records.value = _records.value.filterNot { it.id == id }
            persist()
        }
    }

    /**
     * 履歴1件を訂正する。保存が終わるまで待ち、保存できたら true を返す。
     * 保存に失敗したら一覧の値も元に戻して false を返すので、画面側は訂正ダイアログを
     * 閉じずに内容を残したまま再試行できる。キャンセルすれば訂正は確定しない。
     * 読み込みに失敗して保存を止めている間は、一時的な訂正値が再読み込みの保存に
     * 紛れ込まないよう、一覧を変更する前に false を返す。
     */
    suspend fun update(id: String, valueText: String, note: String): Boolean {
        val previous: CountRecord
        val pending: Deferred<Boolean>
        synchronized(persistLock) {
            if (loadFailed) return false
            previous = _records.value.firstOrNull { it.id == id } ?: return false
            _records.value = _records.value.map {
                if (it.id == id) it.copy(valueText = valueText, note = note) else it
            }
            pending = persist()
        }
        // 保存の待ち合わせ中に呼び出し元（画面）がキャンセルされても、書き込みの結果を待って
        // 判定し、失敗したら必ず一覧を元に戻す（未確定の訂正が後の保存で確定しないように）
        return withContext(NonCancellable) {
            val saved = pending.await()
            if (!saved) {
                synchronized(persistLock) {
                    _records.value = _records.value.map {
                        if (it.id == id) it.copy(valueText = previous.valueText, note = previous.note) else it
                    }
                }
            }
            saved
        }
    }

    fun clear() {
        synchronized(persistLock) {
            _records.value = emptyList()
            persist()
        }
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
     *
     * 実行中にもう一度呼ばれても重ねて開始しない（古い読み込み結果で一覧を巻き戻さない）。
     * 保存待ちの間に画面から追加・削除された履歴は、同じ書き込み処理の中で最新の一覧を
     * 書き直し、ViewModel がクリアされても保存が終わってから閉じる。
     */
    suspend fun reloadFromDisk(): Boolean {
        if (!reloadInProgress.compareAndSet(false, true)) return false
        _reloading.value = true
        try {
            return withContext(NonCancellable) {
                val outcome = load()
                if (outcome.error != null) {
                    _loadError.value = outcome.error
                    return@withContext false
                }
                val job = persistScope.async { finishReload(outcome) }
                lastPersist = job
                job.await()
            }
        } finally {
            _reloading.value = false
            reloadInProgress.set(false)
        }
    }

    /**
     * 再読み込みの本体。persistScope（単一スレッド）の上で最後まで行うので、
     * onCleared が [lastPersist] の完了を待てば、待機中に追加・削除された分の書き直しも
     * 画面の再開を待たずに終わる。
     */
    private fun finishReload(outcome: LoadOutcome): Boolean {
        val merged = mergeRecords(_records.value, outcome.records)
        if (!tryWrite(merged)) {
            // 読み込みは回復したが、引き継ぐ履歴を保存できなかった。元のファイルを
            // 上書きしないよう再読み込みで回復するまでは保存を止めたままにする
            _saveError.value = null
            _loadError.value = RELOAD_SAVE_ERROR_MESSAGE
            return false
        }
        // ここから保存を再開する。一覧への反映と保存の再開を同じロックの中で切り替えるので、
        // 読み込んだ履歴が入る前に画面からの変更が保存されたり、その変更が取りこぼされたりしない
        val latest: List<CountRecord>
        synchronized(persistLock) {
            val current = mergeRecords(_records.value, outcome.records)
            latest = current
            _records.value = current
            loadFailed = false
        }
        if (latest != merged && !tryWrite(latest)) {
            // 読み込みは回復して一覧にも反映できたが、待機中の変更を保存できなかった。
            // 保存エラーの表示と再試行（retrySave）に任せる
            _saveError.value = SAVE_ERROR_MESSAGE
            _loadError.value = null
            return false
        }
        _saveError.value = null
        _loadError.value = null
        return true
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

    private fun persist(): Deferred<Boolean> = synchronized(persistLock) {
        if (loadFailed) {
            // 読み込めていない履歴ファイルは上書きしない（再読み込みで回復するまで保存しない）
            return@synchronized CompletableDeferred(false)
        }
        persistSnapshot(_records.value)
    }

    private fun persistSnapshot(snapshot: List<CountRecord>): Deferred<Boolean> {
        val job = persistScope.async {
            val saved = tryWrite(snapshot)
            _saveError.value = if (saved) null else SAVE_ERROR_MESSAGE
            saved
        }
        lastPersist = job
        return job
    }

    private fun tryWrite(records: List<CountRecord>): Boolean =
        runCatching { writeAtomically(records) }.isSuccess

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
