package com.yomidroid.intake

import android.content.Context
import android.util.Log
import com.yomidroid.data.AppDatabase
import com.yomidroid.data.ReceivedTextEntity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Hand-off between the intent entry point (MainActivity) and the Now → Parse tab,
 * plus persistence of the received-text log.
 */
object IntakeRepository {
    private const val TAG = "IntakeRepository"

    /** A request for the analyzer to show + analyze [text]. [seq] makes repeated identical sends distinct. */
    data class AnalyzeRequest(val seq: Long, val text: String)

    private val _pending = MutableStateFlow<AnalyzeRequest?>(null)
    val pending: StateFlow<AnalyzeRequest?> = _pending.asStateFlow()
    private var seq = 0L

    // One writer, in arrival order: bursts of lines keep their order and the duplicate check sees the previous row.
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    /** Text received from another app: log it, then open it in the analyzer. */
    fun receive(context: Context, incoming: IncomingText) {
        requestAnalyze(incoming.text)
        val dao = AppDatabase.getInstance(context).receivedTextDao()
        val now = System.currentTimeMillis()
        scope.launch {
            try {
                val last = dao.getMostRecent()
                if (TextIntake.shouldRecord(incoming, last?.text, last?.source, last?.timestamp ?: 0L, now)) {
                    dao.insert(
                        ReceivedTextEntity(
                            text = incoming.text,
                            timestamp = now,
                            source = incoming.source,
                            speaker = incoming.speaker,
                            sourcePackage = incoming.sourcePackage,
                            via = incoming.via,
                        )
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to log received text", e)
            }
        }
    }

    /** Open [text] in the analyzer without logging (e.g. re-opening a log entry). */
    @Synchronized
    fun requestAnalyze(text: String) {
        seq += 1
        _pending.value = AnalyzeRequest(seq, text)
    }

    /** Called by the analyzer once it has taken the request. */
    fun consume(request: AnalyzeRequest) {
        _pending.compareAndSet(request, null)
    }
}
