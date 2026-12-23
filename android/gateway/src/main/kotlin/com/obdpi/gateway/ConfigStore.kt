package com.obdpi.gateway

import android.content.Context
import com.obdpi.core.JsonUtil
import com.obdpi.core.Log
import com.obdpi.core.config.ConfigError
import com.obdpi.core.config.ConfigLoader
import com.obdpi.core.dbc.DbcDatabase
import com.obdpi.core.dbc.DbcError
import com.obdpi.core.vehicle.VehicleLibrary
import com.obdpi.core.vehicle.VehicleProfile
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.security.MessageDigest

/**
 * Thư mục làm việc của gateway trên máy Android:
 *   /sdcard/Android/data/com.obdpi.gateway/files/obdpi/
 *     config/    <x>.yaml  hồ sơ ADAPTER (bản đóng gói trong APK, CÙNG file với config/ của repo)
 *     vehicles/  <id>.yaml hồ sơ XE — một app cho nhiều hãng xe; thêm bằng nút "Nhập hồ sơ xe" hoặc adb push
 *     dbc/       <x>.dbc
 *     logs/      log CAN (candump), markers, signals CSV, phiên dò DID -> `adb pull` về PC để phân tích
 *
 * Có thể sửa / thêm file bằng `adb push` mà không cần build lại APK. Khi cài APK mới:
 *   - file bạn CHƯA sửa -> được cập nhật theo bản mới trong APK,
 *   - file bạn ĐÃ sửa tay -> giữ nguyên (ghi log để biết), xoá file đó nếu muốn lấy lại bản trong APK.
 */
class ConfigStore(private val context: Context) {
    val root: File = File(context.getExternalFilesDir(null) ?: context.filesDir, "obdpi")
    val configDir = File(root, "config")
    val dbcDir = File(root, "dbc")
    val vehiclesDir = File(root, "vehicles")
    val logsDir = File(root, "logs")
    private val manifestFile = File(root, ".bundled.json")

    /** Chép asset -> thư mục làm việc. Trả về danh sách file được giữ vì người dùng đã sửa. */
    fun sync(): List<String> {
        root.mkdirs()
        logsDir.mkdirs()
        val old = readManifest()
        val next = LinkedHashMap<String, String>()
        val kept = mutableListOf<String>()
        for (sub in listOf("config", "dbc", "vehicles")) {
            val names = context.assets.list("obdpi/$sub") ?: emptyArray()
            File(root, sub).mkdirs()
            for (name in names) {
                val rel = "$sub/$name"
                val bundled = context.assets.open("obdpi/$rel").use { it.readBytes() }
                val bundledHash = sha256(bundled)
                val target = File(root, rel)
                val current = if (target.isFile) sha256(target.readBytes()) else null
                when {
                    current == null || current == bundledHash || current == old[rel] -> {
                        if (current != bundledHash) target.writeBytes(bundled)
                        next[rel] = bundledHash
                    }
                    else -> { // người dùng đã sửa -> giữ, nhớ hash cũ để lần sau vẫn nhận ra là "đã sửa"
                        kept += rel
                        old[rel]?.let { next[rel] = it }
                        Log.i(TAG, "Giữ $rel (bạn đã sửa trên máy). Xoá file này nếu muốn dùng bản trong APK.")
                    }
                }
            }
        }
        manifestFile.writeText(JsonUtil.encode(next))
        return kept
    }

    /** Các hồ sơ config chạy được trên Android (bỏ socketcan — chỉ có ở bản Python trên Linux). */
    fun profiles(): List<String> = (configDir.listFiles { f -> f.isFile && f.extension == "yaml" } ?: emptyArray())
        .map { it.name }
        .filter { name ->
            try {
                ConfigLoader.load(File(configDir, name)).transport.type != "socketcan"
            } catch (_: Exception) {
                true // config lỗi vẫn hiện để người dùng thấy thông báo lỗi khi Start
            }
        }
        .sorted()

    fun configFile(profile: String) = File(configDir, profile)

    fun vehicleLibrary() = VehicleLibrary(vehiclesDir)

    /** Hồ sơ xe có trên máy (file lỗi vẫn liệt kê, kèm thông báo lỗi). */
    fun vehicles(): List<VehicleProfile> = vehicleLibrary().profiles()

    /**
     * Nhập file người dùng chọn (USB, Download...): `.yaml`/`.yml` -> vehicles/ (kiểm tra là hồ sơ xe hợp lệ, ghép được
     * lên hồ sơ adapter), `.dbc` -> dbc/ (kiểm tra đọc được). File sai -> ConfigError, không ghi gì.
     * Trùng tên -> thay file cũ (nhập lại = cập nhật). Trả về file đã ghi.
     */
    fun importFile(displayName: String, bytes: ByteArray): File {
        val name = File(displayName).name.replace(Regex("[^A-Za-z0-9._-]"), "_")
        val lower = name.lowercase()
        val (dir, target) = when {
            lower.endsWith(".yaml") -> vehiclesDir to name
            lower.endsWith(".yml") -> vehiclesDir to name.dropLast(4) + ".yaml"
            lower.endsWith(".dbc") -> dbcDir to name
            else -> throw ConfigError("$displayName: chỉ nhận hồ sơ xe .yaml hoặc file .dbc")
        }
        if (bytes.size > 4 * 1024 * 1024) throw ConfigError("$displayName: file quá lớn (> 4 MB)")
        dir.mkdirs()
        val dst = File(dir, target)
        val tmp = File(dir, ".$target.tmp") // đuôi .tmp: không lọt vào danh sách hồ sơ khi đang kiểm tra
        tmp.writeBytes(bytes)
        try {
            if (dir == dbcDir) {
                try {
                    DbcDatabase.load(tmp)
                } catch (e: DbcError) {
                    throw ConfigError("$displayName: DBC lỗi — ${e.message}")
                }
            } else {
                ConfigLoader.readVehicle(tmp)
                // ghép thử lên hồ sơ adapter thật: bắt key sai / poll sai ngay lúc nhập, không phải lúc Start
                val base = File(configDir, BASE_FOR_CHECK).takeIf { it.isFile }
                if (base != null) ConfigLoader.load(base, tmp)
            }
            if (!tmp.renameTo(dst)) {
                tmp.copyTo(dst, overwrite = true)
            }
        } catch (e: ConfigError) {
            throw ConfigError(e.message!!.replace(tmp.name, target))
        } finally {
            tmp.delete()
        }
        Log.i(TAG, "Đã nhập ${dst.path}")
        return dst
    }

    /** Log candump đã ghi (mới nhất trước) — để phát lại (replay). */
    fun logs(): List<File> = (logsDir.listFiles { f -> f.isFile && f.extension == "log" } ?: emptyArray())
        .sortedByDescending { it.lastModified() }

    private fun readManifest(): MutableMap<String, String> = try {
        if (!manifestFile.isFile) mutableMapOf()
        else JsonUtil.json.parseToJsonElement(manifestFile.readText()).jsonObject
            .mapValues { (it.value as JsonPrimitive).content }.toMutableMap()
    } catch (_: Exception) {
        mutableMapOf()
    }

    private fun sha256(b: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    companion object {
        private const val TAG = "config"

        /** Hồ sơ adapter dùng để kiểm tra hồ sơ xe khi nhập / khi lưu từ màn hình dò DID. */
        const val BASE_FOR_CHECK = "vgate_icar_pro_2s.yaml"
    }
}
