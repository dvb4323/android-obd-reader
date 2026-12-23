package com.obdpi.core.vehicle

import com.obdpi.core.config.AppConfig
import com.obdpi.core.config.ConfigError
import com.obdpi.core.config.ConfigLoader
import com.obdpi.core.config.VehicleConfig
import com.obdpi.core.obd.Vin
import java.io.File
import java.text.Normalizer

/**
 * Thư viện HỒ SƠ XE (vehicles/<id>.yaml) — một app cho nhiều hãng xe, giống app đi kèm adapter OBD.
 * Bản Kotlin của src/obdpi/vehicles.py (cùng luật chấm điểm, cùng định dạng file).
 *
 * Mỗi file mô tả MỘT dòng xe: cách đọc tín hiệu (protocol, PID/DID cần poll, DBC + mapping) và luật TỰ NHẬN XE theo
 * VIN. Hồ sơ adapter (config/<x>.yaml) giữ phần không phụ thuộc xe: Bluetooth, WebSocket, log, interlock (an toàn).
 * Thêm xe mới = thêm 1 file (nút "Nhập hồ sơ xe" hoặc `adb push`), KHÔNG cần build lại APK.
 */
object Vehicles {
    const val AUTO = "auto" // chọn hồ sơ theo VIN đọc được
    const val GENERIC = "generic" // không ghép hồ sơ xe: chỉ PID OBD chuẩn của hồ sơ adapter

    /**
     * Điểm khớp VIN: 0 = không khớp. vin_pattern khớp = 4, wmi khớp = 2; khai báo years và năm khớp +1
     * (pattern luôn thắng hồ sơ cả hãng, kể cả khi hồ sơ hãng có years).
     *
     * Có vin_pattern thì CHỈ xét pattern: hồ sơ dò riêng cho một chiếc X3 không được tự nhận nhầm sang BMW khác.
     */
    fun matchScore(v: VehicleConfig, vin: String?): Int {
        if (vin == null || vin.length != 17) return 0
        val u = vin.uppercase()
        var score = when {
            v.vinPattern != null && v.vinPattern!!.isNotEmpty() -> if (Regex(v.vinPattern!!).containsMatchIn(u)) 4 else return 0
            v.wmi.isNotEmpty() && u.substring(0, 3) in v.wmi.map { it.uppercase() } -> 2
            else -> return 0
        }
        if (v.years.isNotEmpty()) {
            val year = Vin.resolveModelYear(u) ?: return 0
            if (year < v.years[0] || year > v.years[1]) return 0
            score += 1
        }
        return score
    }

    /** "BMW X3 của tôi" -> "bmw_x3_cua_toi" (tên file hồ sơ xe). */
    fun slugify(name: String): String {
        val n = Normalizer.normalize(name.replace("đ", "d").replace("Đ", "D"), Normalizer.Form.NFKD)
        val s = n.replace(Regex("\\p{M}+"), "").lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')
        return s.take(48).ifEmpty { "xe" }
    }

    /** vehicles/<id>.yaml chưa tồn tại (thêm _2, _3... nếu trùng) — không bao giờ ghi đè hồ sơ đã có. */
    fun uniqueFile(dir: File, baseId: String): File {
        var f = File(dir, "$baseId.yaml")
        var n = 2
        while (f.exists()) f = File(dir, "${baseId}_${n++}.yaml")
        return f
    }

    /** Hồ sơ xe đang chạy -> {"id", "name"} cho UI (nằm trong `vehicle.profile` của hello / vehicle_info). */
    fun profileInfo(cfg: AppConfig): Map<String, Any?> = when {
        cfg.vehicleId.isNotEmpty() -> linkedMapOf("id" to cfg.vehicleId, "name" to cfg.vehicle.name.ifEmpty { cfg.vehicleId })
        cfg.transport.type == "simulator" -> linkedMapOf("id" to "simulator", "name" to cfg.vehicle.name.ifEmpty { "Xe giả lập" })
        else -> linkedMapOf("id" to GENERIC, "name" to cfg.vehicle.name.ifEmpty { "OBD chung (chỉ PID chuẩn)" })
    }
}

data class VehicleProfile(
    val id: String, // tên file không đuôi
    val file: File,
    val vehicle: VehicleConfig?, // null = file lỗi (xem [error])
    val error: String? = null,
) {
    val name: String get() = vehicle?.name ?: id

    fun describe(): String {
        val v = vehicle ?: return "$id: LỖI — $error"
        val rules = mutableListOf<String>()
        if (!v.vinPattern.isNullOrEmpty()) rules += "VIN ~ ${v.vinPattern}" else if (v.wmi.isNotEmpty()) rules += "WMI " + v.wmi.joinToString("/")
        if (rules.isNotEmpty() && v.years.isNotEmpty()) rules += "${v.years[0]}–${v.years[1]}" // chỉ có years -> matchScore = 0
        return "$id: ${v.name}" + if (rules.isNotEmpty()) "  [tự nhận: ${rules.joinToString(", ")}]" else "  [chỉ chọn tay]"
    }

    companion object {
        fun read(file: File): VehicleProfile = try {
            VehicleProfile(file.nameWithoutExtension, file, ConfigLoader.readVehicle(file))
        } catch (e: ConfigError) {
            VehicleProfile(file.nameWithoutExtension, file, null, e.message)
        }
    }
}

class VehicleLibrary(val dir: File) {
    fun profiles(): List<VehicleProfile> =
        (dir.listFiles { f -> f.isFile && f.name.endsWith(".yaml") } ?: emptyArray())
            .sortedBy { it.name }
            .map { VehicleProfile.read(it) }

    fun get(id: String): VehicleProfile? = File(dir, "$id.yaml").takeIf { it.isFile }?.let { VehicleProfile.read(it) }

    /** Hồ sơ khớp VIN nhất (điểm cao nhất, hoà thì theo tên file), null nếu không hồ sơ nào khớp. [skip]: id bỏ qua. */
    fun match(vin: String?, skip: Set<String> = emptySet()): VehicleProfile? {
        var best: VehicleProfile? = null
        var bestScore = 0
        for (p in profiles()) { // đã sắp theo tên file -> hoà điểm thì file đứng trước thắng
            val v = p.vehicle ?: continue
            if (p.id in skip) continue
            val s = Vehicles.matchScore(v, vin)
            if (s > bestScore) {
                best = p
                bestScore = s
            }
        }
        return best
    }

    /** Tên hồ sơ (id), đường dẫn file, hoặc null/"generic" -> file để ghép (null = không ghép). */
    fun resolve(choice: String?): File? {
        if (choice.isNullOrEmpty() || choice == Vehicles.GENERIC) return null
        val f = File(choice)
        if (f.name.endsWith(".yaml") && f.isFile) return f
        return get(choice)?.file ?: throw ConfigError(
            "Không có hồ sơ xe '$choice' trong $dir (có: ${profiles().joinToString(", ") { it.id }.ifEmpty { "(trống)" }})",
        )
    }

    /** Ghép thử MỌI hồ sơ xe lên hồ sơ adapter [base] -> {id: null nếu hợp lệ, hoặc thông báo lỗi}. */
    fun check(base: File): Map<String, String?> = profiles().associate { p ->
        p.id to try {
            ConfigLoader.load(base, p.file)
            null
        } catch (e: ConfigError) {
            e.message
        }
    }
}
