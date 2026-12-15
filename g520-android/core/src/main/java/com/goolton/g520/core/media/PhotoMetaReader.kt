package com.goolton.g520.core.media

import androidx.exifinterface.media.ExifInterface
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.util.Locale

/**
 * 照片元数据。
 *
 * 字段全部可空：任一字段缺失都只记 warning，不因此丢弃照片。
 * [id] 是业务 `photo_id`（例如 `b001_i001`），**不等于**媒体列表的 `file.id`；
 * 前者用于 `photo_received` 删除确认，后者只用于拼 `/raw/image/{id}` 下载地址。
 */
data class PhotoMeta(
    val id: String? = null,
    val path: String? = null,
    /** 情绪编码，业务给整数（如 96）。 */
    val emotion: Int? = null,
    val timestampMs: Long? = null,
    /** 经纬度可为 null：JSON 里显式 null 表示设备无定位。 */
    val lat: Double? = null,
    val lon: Double? = null,
    /** gps 字段是否显式存在（含全 null）。 */
    val gpsFromJson: Boolean = false,
    val schemaVersion: Int? = null,
    /** 是否真的读到了业务 JSON；false 表示只有 EXIF 基础字段。 */
    val fromJson: Boolean = false,
    /** 原始业务 JSON 文本，保留给未预见的字段对账用。 */
    val rawJson: String? = null,
    val warnings: List<String> = emptyList()
)

/**
 * 原图元数据读取。
 *
 * 约定的业务 JSON 写在 JPEG 的 EXIF `ImageDescription` 里，形态例如：
 * ```json
 * {
 *   "id": "b001_i001",                       // 图片名称（不含扩展名）
 *   "path": "batch_001/b001_i001.jpg",       // 眼镜端相对路径
 *   "emotion": 96,                           // 情绪编码
 *   "timestamp": "2026-11-01 15:17:00",      // 不带时区，按本地时间解释
 *   "gps": { "lat": 30.25, "lon": 120.15 }
 * }
 * ```
 * 但真实固件（ARGlasses-0058 / v1.1.0）此刻写的是相机默认值 `Exif_JPEG_420`，
 * 所以这里把 JSON 当“增强信息”：有就解析，没有就退回 EXIF 的时间/经纬度，
 * 并且只在文件结构损坏时返回 failure。
 */
object PhotoMetaReader {

    private const val EXIF_TIME_PATTERN = "yyyy:MM:dd HH:mm:ss"

    /** 眼镜端脑机照片的保留文件名前缀，例如 `EEG_b001_i001.jpg`。 */
    const val NAME_PREFIX = "EEG_"

    private val JSON_TAGS = listOf(
        ExifInterface.TAG_IMAGE_DESCRIPTION,
        ExifInterface.TAG_USER_COMMENT,
        // exifinterface 1.3.7 没有 XPComment 常量，用字面量；未知 tag 可能抛异常，下面 runCatching 兜住
        "XPComment"
    )

    /** 只有文件损坏才 failure；业务 JSON 缺失/非法一律降级为 EXIF 字段并记 warning。 */
    fun read(jpegFile: File): Result<PhotoMeta> = runCatching {
        require(jpegFile.isFile && jpegFile.length() > 0L) { "照片不存在或为空" }
        require(isCompleteJpeg(jpegFile)) { "JPEG 结构不完整（缺 SOI/EOI）" }

        val exif = ExifInterface(jpegFile.absolutePath)
        val warnings = mutableListOf<String>()
        val exifGps = exif.latLong?.takeIf { it.size == 2 && validGps(it[0], it[1]) }
        val exifTime = readExifTimeMs(exif, warnings)

        val jsonText = findBusinessJsonText(exif)
        if (jsonText == null) {
            warnings += "未找到业务 JSON（ImageDescription=${exif.getAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION)?.take(32)}）"
            return@runCatching PhotoMeta(
                timestampMs = exifTime,
                lat = exifGps?.get(0),
                lon = exifGps?.get(1),
                fromJson = false,
                warnings = warnings.toList()
            )
        }

        val meta = fromJson(jsonText, exifTime, exifGps?.get(0), exifGps?.get(1))
        meta.copy(warnings = warnings + meta.warnings)
    }

    /**
     * 纯函数：业务 JSON 文本 → [PhotoMeta]。不碰文件系统，便于单测。
     * 解析失败只记 warning，EXIF 时间/经纬度作为兜底。
     */
    fun fromJson(
        jsonText: String,
        fallbackTimestampMs: Long? = null,
        fallbackLat: Double? = null,
        fallbackLon: Double? = null
    ): PhotoMeta {
        val warnings = mutableListOf<String>()
        // 先按严格 JSON 解析；失败再尝试剔除 // 与 /* */ 注释后重试（眼镜端可能照抄带注释的示例）
        val json: JSONObject = runCatching { JSONObject(jsonText) }.getOrNull()
            ?: runCatching { JSONObject(stripJsonComments(jsonText)) }
                .onSuccess { warnings += "业务 JSON 含注释或非法空白，已按去除注释后解析" }
                .getOrNull()
            ?: return PhotoMeta(
                timestampMs = fallbackTimestampMs,
                lat = fallbackLat,
                lon = fallbackLon,
                fromJson = false,
                rawJson = jsonText,
                warnings = listOf("业务 JSON 解析失败，无法解析为 JSON 对象")
            )

        // gps 既可能是嵌套对象，也可能是扁平的 "gps.lat"。
        // 显式全 null（当前模拟照片就是如此）表示“无定位”，不告警、也不回落 EXIF；
        // 只有字段缺失才回落 EXIF，值非法则告警后回落。
        val gps = json.optJSONObject("gps")
        val gpsPresent = gps != null || json.has("gps.lat") || json.has("gps.lon")
        val rawLat = gps?.rawOf("lat") ?: json.rawOf("gps.lat", "lat")
        val rawLon = gps?.rawOf("lon", "lng") ?: json.rawOf("gps.lon", "lon", "lng")
        val explicitNull = gpsPresent && rawLat.isNullOrBlank() && rawLon.isNullOrBlank()

        val jsonLat = gps?.numberOf("lat") ?: json.numberOf("gps.lat", "lat")
        val jsonLon = gps?.numberOf("lon", "lng") ?: json.numberOf("gps.lon", "lon", "lng")
        val gpsValid = jsonLat != null && jsonLon != null && validGps(jsonLat, jsonLon)
        if (!gpsValid && !explicitNull && (jsonLat != null || jsonLon != null)) {
            warnings += "业务 JSON 的 gps 不完整或越界：lat=$jsonLat lon=$jsonLon"
        }
        val lat = when {
            gpsValid -> jsonLat
            explicitNull -> null          // 明确无定位
            else -> fallbackLat
        }
        val lon = when {
            gpsValid -> jsonLon
            explicitNull -> null
            else -> fallbackLon
        }

        val meta = PhotoMeta(
            id = json.stringOf("id", "photo_id", "photoId"),
            path = json.stringOf("path"),
            // 业务字段是整数（如 96）；文本数字也容忍，非数值则记 warning
            emotion = json.numberOf("emotion")?.toInt(),
            timestampMs = json.timestampOf(warnings) ?: fallbackTimestampMs,
            lat = lat,
            lon = lon,
            gpsFromJson = gpsPresent,
            schemaVersion = json.intOf("schema_version", "schemaVersion"),
            fromJson = true,
            rawJson = jsonText
        )
        if (meta.id == null) warnings += "业务 JSON 缺少 id，无法作为 photo_id 回传删除确认"
        if (meta.emotion == null && json.has("emotion")) warnings += "emotion 不是数值：${json.opt("emotion")}"
        return meta.copy(warnings = warnings)
    }

    /**
     * 与媒体列表项、落盘文件名做交叉校验，只产出 warning 不判失败。
     *
     * 媒体文件名带 `EEG_` 前缀（如 `EEG_b001_i001.jpg`），业务 `id` 是 `b001_i001`，
     * 比对时统一去掉目录、扩展名和保留前缀；三者都对不上才告警。
     */
    fun crossCheck(meta: PhotoMeta, fileName: String, mediaId: Int): List<String> {
        val warnings = mutableListOf<String>()
        val actual = normalizeName(fileName)
        val idName = meta.id?.let(::normalizeName)
        val pathName = meta.path?.let(::normalizeName)

        if (idName != null && !idName.equals(actual, ignoreCase = true) &&
            pathName?.equals(actual, ignoreCase = true) != true
        ) {
            warnings += "JSON id=${meta.id} 与落盘文件名 $fileName 不一致"
        }
        if (meta.id == null) warnings += "媒体列表 id=$mediaId 缺少对应 photo_id，不要用它回传删除确认"
        return warnings
    }

    /** 去掉目录、扩展名和 `EEG_` 保留前缀，便于业务 id 与媒体文件名比对。 */
    private fun normalizeName(raw: String): String = raw
        .substringAfterLast('/')
        .substringBeforeLast('.')
        .removePrefix(NAME_PREFIX)

    /**
     * 把解析结果写成 sidecar：`<照片目录>/meta/<文件名>.json`。
     * 同时记下媒体列表的 `media_id`，与业务 `photo_id` 区分开，便于回传删除确认时取值。
     * 写失败不影响照片本身，调用方用 runCatching 兜住即可。
     */
    fun writeSidecar(photo: File, meta: PhotoMeta, mediaId: Int? = null): File {
        val json = JSONObject().apply {
            put("file", photo.name)
            put("size", photo.length())
            put("fromJson", meta.fromJson)
            put("parsedAt", System.currentTimeMillis())
            mediaId?.let { put("media_id", it) }     // /raw/image/{id} 用的数字 ID
            meta.id?.let { put("photo_id", it) }     // photo_received 用的业务 ID
            meta.path?.let { put("path", it) }
            meta.emotion?.let { put("emotion", it) }
            meta.timestampMs?.let { put("timestamp_ms", it) }
            put("lat", meta.lat ?: JSONObject.NULL)
            put("lon", meta.lon ?: JSONObject.NULL)
            put("gpsFromJson", meta.gpsFromJson)
            meta.schemaVersion?.let { put("schema_version", it) }
            meta.rawJson?.let { put("raw", it) }
            put("warnings", JSONArray(meta.warnings))
        }

        val dir = File(photo.parentFile, "meta").apply { mkdirs() }
        val target = File(dir, "${photo.nameWithoutExtension}.json")
        val temp = File(dir, "${target.name}.part")
        temp.writeText(json.toString(2))
        if (!temp.renameTo(target)) {
            temp.copyTo(target, overwrite = true)
            temp.delete()
        }
        return target
    }

    /** 返回第一段形如 {...} 的文本；固件默认值 Exif_JPEG_420 会在这里被跳过。 */
    private fun findBusinessJsonText(exif: ExifInterface): String? {        for (tag in JSON_TAGS) {
            val raw = runCatching { exif.getAttribute(tag) }.getOrNull()
                ?.let(::normalizeExifText) ?: continue
            if (raw.startsWith("{") && raw.endsWith("}")) return raw
        }
        return null
    }

    /** UserComment 常带 "ASCII\0\0\0" / "UNICODE\0" 前缀，另有 BOM 和尾部 \0，需要先剥掉。 */
    private fun normalizeExifText(raw: String): String = raw
        .removePrefix("ASCII\u0000\u0000\u0000")
        .removePrefix("UNICODE\u0000")
        .removePrefix("JIS\u0000\u0000\u0000\u0000\u0000")
        .removePrefix("\uFEFF")
        .trim('\u0000', ' ', '\n', '\r', '\t')

    /**
     * 去掉行注释与块注释，但跳过字符串内部和转义字符，
     * 避免 `"path":"http:... "` 这类值被误伤。
     */
    private fun stripJsonComments(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        var inString = false
        var escaped = false
        while (i < text.length) {
            val c = text[i]
            when {
                inString -> {
                    out.append(c)
                    when {
                        escaped -> escaped = false
                        c == '\\' -> escaped = true
                        c == '"' -> inString = false
                    }
                    i++
                }
                c == '"' -> {
                    inString = true
                    out.append(c)
                    i++
                }
                c == '/' && i + 1 < text.length && text[i + 1] == '/' -> {
                    while (i < text.length && text[i] != '\n') i++
                }
                c == '/' && i + 1 < text.length && text[i + 1] == '*' -> {
                    i += 2
                    while (i + 1 < text.length && !(text[i] == '*' && text[i + 1] == '/')) i++
                    i = (i + 2).coerceAtMost(text.length)
                }
                else -> {
                    out.append(c)
                    i++
                }
            }
        }
        return out.toString()
    }

    private fun readExifTimeMs(exif: ExifInterface, warnings: MutableList<String>): Long? {
        val raw = exif.getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL)
            ?: exif.getAttribute(ExifInterface.TAG_DATETIME)
            ?: return null
        val parsed = parseTime(raw, EXIF_TIME_PATTERN)
        if (parsed == null) warnings += "EXIF 时间无法解析：$raw"
        return parsed
    }

    /**
     * timestamp 支持四种形态：带时区的 ISO8601（当前约定，如 2026-11-01T09:15:00+08:00）、
     * 毫秒整数、秒整数、不带时区的 ISO8601 / EXIF 格式。
     * 带时区的按绝对时刻换算；不带时区的按本机时区解释。
     */
    private fun JSONObject.timestampOf(warnings: MutableList<String>): Long? {
        val raw = stringOf("timestamp", "capture_ts", "time") ?: return null
        raw.toLongOrNull()?.let { value ->
            val ms = when {
                value >= 1_000_000_000_000L -> value        // 毫秒
                value >= 1_000_000_000L -> value * 1_000L   // 秒
                else -> null
            }
            if (ms == null) warnings += "timestamp 数值超出合理区间：$raw"
            return ms
        }

        val parsed = parseIso8601(raw)
            ?: parseTime(raw, "yyyy-MM-dd HH:mm:ss")
            ?: parseTime(raw, EXIF_TIME_PATTERN)
        if (parsed == null) warnings += "timestamp 无法解析：$raw"
        return parsed
    }

    private fun parseIso8601(raw: String): Long? {
        val text = raw.trim()
        return runCatching { OffsetDateTime.parse(text).toInstant().toEpochMilli() }.getOrNull()
            ?: runCatching { Instant.parse(text).toEpochMilli() }.getOrNull()
            ?: runCatching {
                LocalDateTime.parse(text).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            }.getOrNull()
    }

    private fun parseTime(raw: String, pattern: String): Long? = runCatching {
        SimpleDateFormat(pattern, Locale.US).apply { isLenient = false }.parse(raw.trim())?.time
    }.getOrNull()

    private fun JSONObject.stringOf(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
        if (!has(key) || isNull(key)) null
        else optString(key).trim().takeIf { it.isNotEmpty() && !it.equals("null", ignoreCase = true) }
    }

    /** 原始值，仅用于判断“显式 null”与“字段缺失”的区别。 */
    private fun JSONObject.rawOf(vararg keys: String): String? = keys.firstNotNullOfOrNull { key ->
        if (!has(key)) null else if (isNull(key)) "" else optString(key)
    }

    /** 数值读；字符串数字也能容忍（optDouble 会转换），非数值返回 null。 */    private fun JSONObject.numberOf(vararg keys: String): Double? = keys.firstNotNullOfOrNull { key ->
        if (!has(key) || isNull(key)) null else optDouble(key, Double.NaN).takeIf { it.isFinite() }
    }

    private fun JSONObject.intOf(vararg keys: String): Int? = keys.firstNotNullOfOrNull { key ->
        if (!has(key) || isNull(key)) null
        else optDouble(key, Double.NaN).takeIf { it.isFinite() }?.toInt()
    }

    /** 0,0 视为“无定位”，不能当有效坐标。 */
    private fun validGps(lat: Double, lon: Double): Boolean =
        lat.isFinite() && lon.isFinite() && (lat != 0.0 || lon != 0.0) &&
            lat in -90.0..90.0 && lon in -180.0..180.0

    /** FFD8 开头、尾部 128 KB 内能找到 FFD9，才认为下载完整。 */
    private fun isCompleteJpeg(file: File): Boolean = RandomAccessFile(file, "r").use { raf ->
        if (raf.length() < 4L) return false
        val head = ByteArray(2).also { raf.readFully(it) }
        if (head[0] != 0xFF.toByte() || head[1] != 0xD8.toByte()) return false

        val tailSize = minOf(raf.length(), 128L * 1024).toInt()
        val tail = ByteArray(tailSize).also {
            raf.seek(raf.length() - tailSize)
            raf.readFully(it)
        }
        (tailSize - 1 downTo 1).any { i ->
            tail[i - 1] == 0xFF.toByte() && tail[i] == 0xD9.toByte()
        }
    }
}
