package com.obdpi.core.transport

import com.obdpi.core.CanFrame
import com.obdpi.core.Clock
import com.obdpi.core.LinkState
import com.obdpi.core.LinkStatus
import com.obdpi.core.Log
import com.obdpi.core.Sink
import com.obdpi.core.config.ConfigError
import java.io.File

/**
 * Phát lại file log candump đúng nhịp thời gian (bản Kotlin của src/obdpi/transports/replay.py).
 * Timestamp được dời về hiện tại để logic valid/stale hoạt động như chạy thật.
 * Dùng để: teammate dev UI với dữ liệu xe THẬT mà không cần ra xe; demo khi bảo vệ đồ án.
 */
class ReplayTransport(val file: File, val speed: Double = 1.0, val loop: Boolean = true) : Transport("replay") {
    init {
        if (!file.isFile) throw ConfigError("Không tìm thấy file replay: $file")
        if (speed < 0) throw ConfigError("replay speed phải >= 0 (0 = nhanh nhất có thể)")
        stat("frames", 0L)
        stat("loops", 0L)
        stat("skipped_lines", 0L)
        stat("file", file.path)
    }

    override fun run(sink: Sink) {
        sink.accept(LinkStatus(LinkState.UP, "replay ${file.name} x$speed"))
        while (!stopping) {
            var t0Log: Double? = null
            val t0Wall = Clock.monotonic()
            var frames = 0L
            file.bufferedReader(Charsets.ISO_8859_1).use { reader ->
                for (line in reader.lineSequence()) {
                    if (stopping) return
                    val frame = CanFrame.fromCandump(line)
                    if (frame == null) {
                        val s = line.trim()
                        if (s.isNotEmpty() && !s.startsWith("#")) inc("skipped_lines")
                        continue
                    }
                    val first = t0Log ?: frame.ts.also { t0Log = it }
                    if (speed > 0) {
                        val delay = t0Wall + (frame.ts - first) / speed - Clock.monotonic()
                        if (delay > 0.002 && waitStop(delay)) return
                    }
                    frames++
                    inc("frames")
                    sink.accept(frame.withTs(Clock.epoch()))
                }
            }
            if (frames == 0L) {
                val msg = "${file.name}: không có frame hợp lệ (${statLong("skipped_lines")} dòng không đọc được). " +
                    "Cần định dạng `candump -l` hoặc `candump -ta`."
                Log.e(TAG, msg)
                sink.accept(LinkStatus(LinkState.DOWN, msg))
                return
            }
            inc("loops")
            if (!loop) break
            val rest = MIN_PASS_S - (Clock.monotonic() - t0Wall) // file 1 frame không làm ngập engine
            if (rest > 0 && waitStop(rest)) return
        }
        sink.accept(LinkStatus(LinkState.DOWN, "replay kết thúc"))
    }

    companion object {
        private const val TAG = "replay"
        const val MIN_PASS_S = 0.5
    }
}
