package com.obdpi.core.vehicle

import com.obdpi.core.Log
import com.obdpi.core.config.AppConfig
import com.obdpi.core.config.ConfigError
import com.obdpi.core.config.ConfigLoader
import com.obdpi.core.config.FingerprintProbeConfig
import com.obdpi.core.config.VehicleConfig
import com.obdpi.core.elm.Elm327
import com.obdpi.core.elm.ElmException
import com.obdpi.core.elm.ElmTimeout
import com.obdpi.core.elm.NegativeResponse
import com.obdpi.core.obd.Vin
import com.obdpi.core.parseHex
import com.obdpi.core.toHex
import java.io.File
import java.text.Normalizer

/**
 * Thư viện HỒ SƠ XE (vehicles/<id>.yaml) — một app cho nhiều hãng xe, giống app đi kèm adapter OBD.
 * Bản Kotlin của src/obdpi/vehicles.py (cùng luật chấm điểm, cùng định dạng file).
 *
 * Mỗi file mô tả MỘT dòng xe: cách đọc tín hiệu (protocol, PID/DID cần poll, DBC + mapping) và luật TỰ NHẬN XE theo
 * VIN. Hồ sơ adapter (config/<x>.yaml) giữ phần không phụ thuộc xe: Bluetooth, WebSocket, log, interlock (an toàn).
 * Thêm xe mới = thêm 1 file (nút "Nhập hồ sơ xe" hoặc `adb push`), KHÔNG cần build lại APK.
 *
 * TỰ NHẬN XE = VIN + VÂN TAY. VIN chỉ chắc chắn cho biết HÃNG (WMI); ký tự 4-8 mỗi hãng mã hoá một kiểu, nên VIN
 * không đủ để phân biệt hai dòng xe cùng nhà máy, và có xe không trả lời 09 02. Vân tay = vài câu hỏi chỉ đọc mà
 * chỉ đúng dòng xe đó trả lời dương tính (hồ sơ tạo từ phiên dò tự có). An toàn khi hỏi một chiếc xe CHƯA BIẾT:
 *  - VIN đọc được và KHÔNG khớp luật VIN của hồ sơ -> không hỏi gì;
 *  - VIN khớp -> hỏi mọi câu (kể cả kiểu hãng: 6F1 + địa chỉ BMW, 750 + địa chỉ Toyota);
 *  - không có VIN (hoặc hồ sơ không có luật VIN) -> CHỈ hỏi ECU chẩn đoán chuẩn ISO 15765-4 (7E0..7E7 -> 7E8..7EF),
 *    các ID mọi xe OBD-II dành riêng cho chẩn đoán, nên không trùng message thật trên bus.
 * Mọi câu hỏi đi qua Elm327.query (whitelist chỉ-đọc).
 */
object Vehicles {
    const val AUTO = "auto" // chọn hồ sơ theo VIN + vân tay đọc được
    const val GENERIC = "generic" // không ghép hồ sơ xe: chỉ PID OBD chuẩn của hồ sơ adapter
    const val NEGATIVE = "-" // kết quả vân tay: ECU trả lời "không có" (NRC 11/12/31) hoặc phản hồi sai tiền tố
    const val MAX_PROBES = 32 // tổng số câu hỏi vân tay mỗi lần kết nối (mọi hồ sơ cộng lại)
    private val DECISIVE_NRC = setOf(0x11, 0x12, 0x31) // service / sub-function / LID-DID không hỗ trợ
    private const val TAG = "vehicles"

    private fun normVin(vin: String?): String? = vin?.takeIf { it.length == 17 }?.uppercase()

    private fun hasVinRules(v: VehicleConfig) = !v.vinPattern.isNullOrEmpty() || v.wmi.isNotEmpty()

    /** CAN ID nhận phản hồi: khai báo, hoặc header + 8 (ECU chẩn đoán 11-bit). */
    fun probeRx(p: FingerprintProbeConfig): String = (p.rx ?: "%03X".format(p.header.toInt(16) + 8)).uppercase()

    /** Khoá kết quả của một câu hỏi (header|rx|ext_addr|ext_rx|request) — hai hồ sơ hỏi cùng câu thì chỉ gửi một lần. */
    fun probeKey(p: FingerprintProbeConfig): String = listOf(
        p.header.uppercase(), probeRx(p), (p.extAddr ?: "").uppercase(), (p.extRx ?: "").uppercase(),
        p.request.replace(" ", "").uppercase(),
    ).joinToString("|")

    /** Câu hỏi tới ECU chẩn đoán chuẩn ISO 15765-4 (7E0..7E7, trả lời +8, không địa chỉ mở rộng). */
    fun isStandardProbe(p: FingerprintProbeConfig): Boolean {
        if (p.extAddr != null || p.header.length != 3) return false
        val h = p.header.toInt(16)
        return h in 0x7E0..0x7E7 && probeRx(p).toInt(16) == h + 8
    }

    /** Phần điểm VIN (không tính vân tay): vin_pattern khớp = 4, wmi khớp = 2, không khớp / không VIN = 0. */
    private fun vinScore(v: VehicleConfig, vin: String?): Int {
        if (vin == null || !hasVinRules(v)) return 0
        val p = v.vinPattern
        if (!p.isNullOrEmpty()) return if (Regex(p).containsMatchIn(vin)) 4 else 0
        return if (vin.substring(0, 3) in v.wmi.map { it.uppercase() }) 2 else 0
    }

    private fun yearsOk(v: VehicleConfig, vin: String?): Boolean {
        if (vin == null || v.years.isEmpty()) return true // không VIN thì không kiểm được năm
        // VIN không ghi năm (BMW sản xuất ở châu Âu để "0" ở ký tự 10): không kiểm được, không loại
        val year = Vin.resolveModelYear(vin) ?: return true
        return year in v.years[0]..v.years[1]
    }

    /** Câu hỏi vân tay của hồ sơ [v] được phép gửi tới xe có [vin] (null = chưa đọc được) — xem chú thích object. */
    fun sendableProbes(v: VehicleConfig, vin: String?): List<FingerprintProbeConfig> {
        val u = normVin(vin)
        if (u != null && hasVinRules(v)) {
            if (vinScore(v, u) == 0 || !yearsOk(v, u)) return emptyList() // VIN nói rõ không phải xe này -> không hỏi
            return v.fingerprint
        }
        return v.fingerprint.filter { isStandardProbe(it) }
    }

    /** Gộp câu hỏi vân tay của mọi hồ sơ (bỏ trùng, tối đa [MAX_PROBES]) cho xe có [vin]. */
    fun probesToSend(vehicles: List<VehicleConfig>, vin: String?): List<FingerprintProbeConfig> {
        val out = mutableListOf<FingerprintProbeConfig>()
        val seen = HashSet<String>()
        for (v in vehicles) {
            for (p in sendableProbes(v, vin)) {
                val k = probeKey(p)
                if (k in seen) continue
                if (out.size >= MAX_PROBES) {
                    Log.w(TAG, "Quá $MAX_PROBES câu hỏi vân tay -> bỏ bớt (hồ sơ ${v.name})")
                    return out
                }
                seen += k
                out += p
            }
        }
        return out
    }

    /**
     * true = mọi câu hỏi được phép gửi đều đúng; false = có câu sai (không hỗ trợ / sai độ dài); null = chưa kết luận
     * (không có vân tay, chưa hỏi, hoặc có câu không ai trả lời).
     */
    fun fingerprintVerdict(v: VehicleConfig, vin: String?, results: Map<String, String>?): Boolean? {
        if (results == null) return null
        val probes = sendableProbes(v, vin)
        if (probes.isEmpty()) return null
        var unknown = false
        for (p in probes) {
            val r = results[probeKey(p)]
            if (r == null) {
                unknown = true
            } else if (r == NEGATIVE || (p.length != null && r.length / 2 != p.length)) {
                return false
            }
        }
        return if (unknown) null else true
    }

    /**
     * Điểm tự nhận xe, 0 = không khớp. VIN: vin_pattern khớp = 4, wmi khớp = 2 (có vin_pattern thì CHỈ xét pattern:
     * hồ sơ dò riêng một chiếc X3 không nhận nhầm sang BMW khác). Vân tay đúng +3, sai -> 0 (dù VIN khớp).
     * Khai báo years: năm theo VIN ngoài khoảng -> 0, trong khoảng +1. Hồ sơ có luật VIN mà VIN đọc được không khớp
     * -> 0 (VIN mạnh hơn vân tay). Không đọc được VIN: chỉ còn vân tay (câu hỏi ECU chuẩn).
     *
     * [probes] = kết quả vân tay ({probeKey: hex dữ liệu | NEGATIVE}); null = chưa hỏi (chỉ xét VIN như trước).
     */
    fun matchScore(v: VehicleConfig, vin: String?, probes: Map<String, String>? = null): Int {
        val u = normVin(vin)
        val fp = fingerprintVerdict(v, u, probes)
        if (fp == false) return 0
        var score = vinScore(v, u)
        if (u != null && hasVinRules(v) && score == 0) return 0
        if (fp == true) score += 3
        if (score == 0 || !yearsOk(v, u)) return 0
        if (u != null && v.years.isNotEmpty() && Vin.resolveModelYear(u) != null) score += 1 // chỉ cộng khi VIN ghi năm
        return score
    }

    /**
     * Gửi các câu hỏi vân tay -> {probeKey: hex dữ liệu sau tiền tố | NEGATIVE}. Không ai trả lời / NRC khác (đang bận,
     * điều kiện chưa đúng...) -> không ghi gì (chưa kết luận). Mất kết nối adapter ([ElmTimeout]) -> ném lên.
     */
    fun runProbes(elm: Elm327, probes: List<FingerprintProbeConfig>): Map<String, String> {
        val results = LinkedHashMap<String, String>()
        try {
            for (p in probes) {
                val req = p.request.replace(" ", "").uppercase()
                val raw = parseHex(req) ?: continue
                val prefix = byteArrayOf((raw[0] + 0x40).toByte()) + raw.copyOfRange(1, raw.size)
                val rx = probeRx(p)
                val resp = try {
                    elm.setReceiveAddress(rx)
                    elm.query(req, header = p.header.uppercase(), extAddr = p.extAddr?.toInt(16), extRx = p.extRx?.toInt(16))
                } catch (e: NegativeResponse) {
                    if (e.nrc in DECISIVE_NRC) results[probeKey(p)] = NEGATIVE
                    continue
                } catch (e: ElmTimeout) {
                    throw e
                } catch (_: ElmException) {
                    continue
                }
                val payload = resp[rx.toInt(16)] ?: resp.values.firstOrNull() ?: ByteArray(0)
                val okPrefix = payload.size >= prefix.size && payload.copyOfRange(0, prefix.size).contentEquals(prefix)
                results[probeKey(p)] = if (okPrefix) payload.copyOfRange(prefix.size, payload.size).toHex() else NEGATIVE
            }
        } finally {
            try { // trả ELM về OBD chuẩn (tắt CEA, bỏ bộ lọc nhận) cho phần còn lại của phiên
                elm.setExtendedAddress(null)
                elm.setReceiveAddress(null)
            } catch (_: ElmException) {
            }
        }
        if (probes.isNotEmpty()) Log.i(TAG, "Vân tay xe: ${results.size}/${probes.size} câu có kết quả")
        return results
    }

    /**
     * Chế độ Tự nhận (GatewayService): VIN + vân tay vừa đọc -> id hồ sơ cần chuyển sang ("" = OBD chung), hoặc null =
     * giữ hồ sơ đang chạy [current]. Tránh khởi động lại vô ích / qua lại:
     *  - không có bằng chứng (không VIN, vân tay không ai trả lời) -> giữ;
     *  - hồ sơ đang chạy KHÔNG bị bác bỏ (VIN không mâu thuẫn, vân tay không sai) và điểm không thấp hơn -> giữ;
     *  - vân tay của hồ sơ đang chạy lần này chưa ai trả lời (ECU chưa thức...) -> chỉ đổi khi hồ sơ tốt nhất được
     *    vân tay XÁC NHẬN.
     */
    fun autoChoice(lib: VehicleLibrary, current: String, vin: String?, probes: Map<String, String>, skip: Set<String> = emptySet()): String? {
        val u = normVin(vin)
        if (u == null && probes.isEmpty()) return null
        val best = lib.match(u, probes, skip)
        val want = best?.id ?: ""
        if (want == current) return null
        val cur = if (current.isEmpty() || current in skip) null else lib.get(current)?.vehicle
        if (cur != null) {
            val verdict = fingerprintVerdict(cur, u, probes)
            val vinContradicts = u != null && hasVinRules(cur) && (vinScore(cur, u) == 0 || !yearsOk(cur, u))
            if (verdict != false && !vinContradicts) {
                val curScore = matchScore(cur, u, probes)
                val bestScore = best?.vehicle?.let { matchScore(it, u, probes) } ?: 0
                val inconclusive = verdict == null && sendableProbes(cur, u).isNotEmpty()
                val bestConfirmed = best?.vehicle?.let { fingerprintVerdict(it, u, probes) } == true
                if (curScore >= bestScore || (inconclusive && !bestConfirmed)) return null
            }
        }
        return want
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
        if (v.fingerprint.isNotEmpty()) rules += "vân tay ${v.fingerprint.size} câu hỏi"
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

    /** Hồ sơ hợp lệ có vân tay (theo thứ tự tên file) — danh sách để transport hỏi xe ([ElmConfig.fingerprints]). */
    fun fingerprinted(): List<VehicleConfig> = profiles().mapNotNull { it.vehicle }.filter { it.fingerprint.isNotEmpty() }

    /**
     * Hồ sơ khớp nhất theo VIN + vân tay [probes] (điểm cao nhất, hoà thì theo tên file), null nếu không hồ sơ nào
     * khớp. [skip]: id bỏ qua.
     */
    fun match(vin: String?, probes: Map<String, String>? = null, skip: Set<String> = emptySet()): VehicleProfile? {
        var best: VehicleProfile? = null
        var bestScore = 0
        for (p in profiles()) { // đã sắp theo tên file -> hoà điểm thì file đứng trước thắng
            val v = p.vehicle ?: continue
            if (p.id in skip) continue
            val s = Vehicles.matchScore(v, vin, probes)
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
