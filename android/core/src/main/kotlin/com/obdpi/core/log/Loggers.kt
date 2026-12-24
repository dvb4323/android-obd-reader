package com.obdpi.core.log

import com.obdpi.core.CanFrame
import com.obdpi.core.Clock
import com.obdpi.core.Contract
import com.obdpi.core.Log
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Ghi log ra bộ nhớ (bản Kotlin của src/obdpi/logger.py) — CÙNG định dạng để `python main.py analyze` đọc được
 * log ghi trên Android:
 *  - CandumpLogger : CAN thô `(ts) can0 ID#DATA` (SavvyCAN, can-utils, cantools, python-can mở được).
 *  - markers CSV   : mốc thời gian có nhãn ("steer_left", "gear_D"...) để đối chiếu khi reverse-engineer.
 *  - SignalCsvLogger: tín hiệu đã decode để vẽ biểu đồ bằng Excel.
 */
class DiskFullException(message: String) : IOException(message)

object Retention {
    private const val MB = 1024.0 * 1024.0

    // Chỉ xoá file DO OBDPI tạo ra: 20261126_101500[_label][_partN].log, ..._markers.csv, ..._signals.csv, probe_*.json
    private val OWNED = Regex("^(probe_)?\\d{8}_\\d{6}.*\\.(log|csv|json)$")

    /**
     * Xoá log CŨ nhất cho tới khi tổng dung lượng <= keepMb và bộ nhớ còn >= minFreeMb.
     * Ném [DiskFullException] nếu đã xoá hết log cũ mà vẫn thiếu chỗ -> caller tạm ngừng ghi log.
     */
    fun enforce(dir: File, keepMb: Double, minFreeMb: Double, protect: Collection<File> = emptyList()): List<File> {
        if (keepMb <= 0 && minFreeMb <= 0) return emptyList()
        val keep = protect.map { it.absoluteFile }.toSet()
        val files = (dir.listFiles() ?: emptyArray()).filter { it.isFile && OWNED.matches(it.name) }
            .sortedBy { it.lastModified() }
        var total = files.sumOf { it.length() }
        val deleted = mutableListOf<File>()
        fun lowSpace() = minFreeMb > 0 && dir.usableSpace < minFreeMb * MB
        for (f in files) {
            if (!((keepMb > 0 && total > keepMb * MB) || lowSpace())) break
            if (f.absoluteFile in keep) continue
            val size = f.length()
            if (f.delete()) {
                total -= size
                deleted += f
            }
        }
        if (deleted.isNotEmpty()) Log.i("logger", "Dọn log cũ: xoá ${deleted.size} file (còn %.0f MB trong $dir)".format(total / MB))
        if (lowSpace()) {
            throw DiskFullException("Bộ nhớ chỉ còn %.0f MB (< logging.min_free_mb=%s)".format(dir.usableSpace / MB, minFreeMb))
        }
        return deleted
    }
}

private fun safeLabel(label: String): String = label.replace(Regex("[^A-Za-z0-9_-]+"), "_").trim('_').take(40)

private fun sessionName(label: String): String {
    val base = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.ROOT).format(Date())
    val l = safeLabel(label)
    return if (l.isEmpty()) base else "${base}_$l"
}

class CandumpLogger(
    val dir: File,
    label: String = "",
    rotateMb: Double = 50.0,
    private val channel: String = "can0",
    private val keepMb: Double = 0.0,
    private val minFreeMb: Double = 0.0,
) {
    val session: String = sessionName(label)
    private val rotateBytes = (rotateMb * 1024 * 1024).toLong()
    private var writer: BufferedWriter? = null
    private var bytes = 0L
    private var part = 0
    private var lastFlush = Clock.monotonic()
    var frames = 0L
        private set
    val markersFile = File(dir, "${session}_markers.csv")
    var currentFile: File? = null
        private set

    init {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Không tạo được thư mục log $dir")
    }

    private fun open() {
        val suffix = if (part > 0) "_part$part" else ""
        val f = File(dir, "$session$suffix.log")
        currentFile = f
        Retention.enforce(dir, keepMb, minFreeMb, protect = listOf(f, markersFile, File(dir, "${session}_signals.csv")))
        writer = BufferedWriter(OutputStreamWriter(java.io.FileOutputStream(f, true), Charsets.US_ASCII), 64 * 1024)
        bytes = 0
        Log.i("logger", "Ghi CAN log: $f")
    }

    fun write(frame: CanFrame) {
        if (writer == null) open()
        val w = writer!!
        val line = frame.toCandump(channel)
        w.write(line)
        w.write("\n")
        bytes += line.length + 1
        frames++
        if (bytes >= rotateBytes) {
            w.close()
            writer = null
            part++
        } else if (Clock.monotonic() - lastFlush > 1.0) {
            w.flush()
            lastFlush = Clock.monotonic()
        }
    }

    fun mark(label: String, ts: Double = Clock.epoch()): File {
        val isNew = !markersFile.exists()
        markersFile.appendText(buildString {
            if (isNew) append("ts,label\n")
            append("%.6f".format(Locale.ROOT, ts)).append(',').append(csvField(label)).append('\n')
        }, Charsets.UTF_8)
        return markersFile
    }

    fun close() {
        writer?.close()
        writer = null
    }
}

/**
 * Mỗi dòng = 1 ảnh chụp trạng thái. Cột cố định, rồi tới tín hiệu bổ sung (`extra`: coolant_c, battery_v...), rồi `stale`.
 *
 * `stale` = các tín hiệu trong dòng đó đang mang giá trị CŨ (ECU đã ngừng gửi), cách nhau bằng "|".
 * Khi vẽ biểu đồ/tính toán phải bỏ các ô này. Ô trống = chưa từng có dữ liệu.
 */
class SignalCsvLogger(dir: File, session: String, hz: Double = 10.0, extra: Collection<String> = emptyList()) {
    val file = File(dir, "${session}_signals.csv")
    private val writer: BufferedWriter
    private val minDt = 1.0 / hz
    private var last = 0.0
    private var lastFlush = Clock.monotonic()
    private val extra = extra.distinct().filter { it !in Contract.CORE_NAMES }

    init {
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Không tạo được thư mục log $dir")
        writer = BufferedWriter(OutputStreamWriter(java.io.FileOutputStream(file, true), Charsets.UTF_8))
        writer.write((FIELDS + this.extra + "stale").joinToString(",") { csvField(it) })
        writer.write("\n")
        writer.flush()
    }

    fun write(snap: Map<String, Any?>) {
        val now = Clock.monotonic()
        if (now - last < minDt) return
        last = now
        val il = snap["interlock"] as? Map<*, *>
        val link = snap["link"] as? Map<*, *>
        val more = snap["extra"] as? Map<*, *>
        val valid = snap["valid"] as? Map<*, *>
        val moreValid = snap["extra_valid"] as? Map<*, *>
        val stale = Contract.CORE_NAMES.filter { snap[it] != null && valid?.get(it) != true } +
            extra.filter { more?.get(it) != null && moreValid?.get(it) != true }
        val row = buildList {
            add((snap["ts"] as? Double)?.let { "%.3f".format(Locale.ROOT, it) }) // không ghi kiểu 1.7E9
            add(snap["seq"])
            for (n in Contract.CORE_NAMES) add(snap[n])
            add(snap["engine_running"])
            add(il?.get("ok"))
            add((il?.get("reasons") as? List<*>)?.joinToString("|") ?: "")
            add(link?.get("state"))
            for (n in extra) add(more?.get(n))
            add(stale.joinToString("|"))
        }
        writer.write(row.joinToString(",") { csvField(pyStr(it)) })
        writer.write("\n")
        if (now - lastFlush >= FLUSH_S) { // app bị tắt đột ngột chỉ mất tối đa ~1 s cuối
            writer.flush()
            lastFlush = now
        }
    }

    fun close() = writer.close()

    companion object {
        private const val FLUSH_S = 1.0
        val FIELDS = listOf("ts", "seq") + Contract.CORE_NAMES + listOf("engine_running", "interlock_ok", "interlock_reasons", "link")
    }
}

/** Giống csv.writer của Python: None -> "", True -> "True". */
private fun pyStr(v: Any?): String = when (v) {
    null -> ""
    true -> "True"
    false -> "False"
    else -> v.toString()
}

private fun csvField(s: String): String =
    if (s.any { it == ',' || it == '"' || it == '\n' || it == '\r' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
