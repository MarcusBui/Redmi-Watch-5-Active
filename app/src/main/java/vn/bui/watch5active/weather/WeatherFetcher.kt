package vn.bui.watch5active.weather

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Criteria
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import androidx.core.content.ContextCompat
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.json.JSONObject

/**
 * Lấy thời tiết hiện tại + dự báo ngày từ Open-Meteo (miễn phí, không cần
 * API key) bằng HttpURLConnection thuần — không thêm dependency.
 *
 * Mã điều kiện Open-Meteo (WMO) được map sang mã điều kiện Xiaomi theo
 * XiaomiWeatherConditions.java (Gadgetbridge): các mã Xiaomi 0-33,
 * trên 33 đồng hồ có thể crash khi hiển thị icon nên chỉ dùng mã ≤ 33.
 * Cách gửi lên đồng hồ (Command type 10) theo XiaomiWeatherService.java:
 * subtype 0 = thời tiết hiện tại, subtype 1 = dự báo ngày.
 */

data class DailyForecast(
    val date: String, // yyyy-MM-dd
    val conditionWmo: Int,
    val minC: Int,
    val maxC: Int,
    val sunriseIso: String, // yyyy-MM-dd'T'HH:mm:ss+07:00
    val sunsetIso: String
)

data class WeatherData(
    val locationName: String,
    val temperatureC: Int,
    val humidity: Int,
    val conditionWmo: Int,
    val windKmh: Double,
    val windDirectionDeg: Int,
    val pressureHpa: Double,
    val fetchedAtMs: Long,
    val daily: List<DailyForecast>
)

/** Mô tả ngắn bằng tiếng Việt cho mã WMO (hiện trên app). */
fun wmoDescription(code: Int): String = when (code) {
    0 -> "Trời quang"
    1 -> "Ít mây"
    2 -> "Mây rải rác"
    3 -> "Nhiều mây"
    45, 48 -> "Sương mù"
    51, 53, 55 -> "Mưa phùn"
    56, 57 -> "Mưa phùn đóng băng"
    61 -> "Mưa nhẹ"
    63 -> "Mưa vừa"
    65 -> "Mưa to"
    66, 67 -> "Mưa đóng băng"
    71 -> "Tuyết nhẹ"
    73 -> "Tuyết vừa"
    75 -> "Tuyết dày"
    77 -> "Hạt tuyết"
    80 -> "Mưa rào nhẹ"
    81 -> "Mưa rào vừa"
    82 -> "Mưa rào to"
    85, 86 -> "Mưa tuyết"
    95 -> "Dông"
    96, 99 -> "Dông kèm mưa đá"
    else -> "Trời quang"
}

/** Map mã WMO (Open-Meteo) sang mã điều kiện Xiaomi (0-33). */
fun wmoToXiaomi(code: Int): Int = when (code) {
    0 -> 0 // CLEAR_SKY
    1, 2 -> 1 // CLOUDY
    3 -> 2 // OVERCAST
    45, 48 -> 18 // MIST
    51, 53, 55 -> 7 // LIGHT_RAIN
    56, 57 -> 19 // FREEZING_RAIN
    61 -> 7 // LIGHT_RAIN
    63 -> 8 // MODERATE_RAIN
    65 -> 9 // HEAVY_RAINFALL
    66, 67 -> 19 // FREEZING_RAIN
    71 -> 14 // LIGHT_SNOW
    73 -> 15 // MODERATE_SNOW
    75 -> 16 // HEAVY_SNOW
    77 -> 13 // SNOW_SHOWERS
    80 -> 3 // SHOWER
    81 -> 8 // MODERATE_RAIN
    82 -> 9 // HEAVY_RAINFALL
    85 -> 13 // SNOW_SHOWERS
    86 -> 16 // HEAVY_SNOW
    95 -> 4 // THUNDERSTORM
    96, 99 -> 4 // THUNDERSTORM
    else -> 0 // CLEAR_SKY
}

/** km/h sang thang Beaufort (Gadgetbridge gửi gió theo Beaufort). */
fun kmhToBeaufort(kmh: Double): Int = when {
    kmh < 1 -> 0
    kmh < 6 -> 1
    kmh < 12 -> 2
    kmh < 20 -> 3
    kmh < 29 -> 4
    kmh < 39 -> 5
    kmh < 50 -> 6
    kmh < 62 -> 7
    kmh < 75 -> 8
    kmh < 89 -> 9
    kmh < 103 -> 10
    kmh < 118 -> 11
    else -> 12
}

/** Key giả "accu:<hash>" — giống Gadgetbridge, dùng cho cả metadata lẫn danh sách vị trí. */
fun locationKeyFor(locationName: String): String =
    "accu:${(locationName.hashCode() and Int.MAX_VALUE) % 1000000}"

/** Định dạng ISO có múi giờ kiểu Gadgetbridge: 2026-12-02T09:30:00+07:00 */
fun formatIsoWithOffset(timeMs: Long): String {
    val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US)
    val s = sdf.format(Date(timeMs))
    return StringBuilder(s).insert(22, ':').toString()
}

class WeatherFetcher(
    private val context: Context,
    private val onLog: (String) -> Unit = {}
) {

    companion object {
        private const val PREFS = "weather_cache"
        private const val CACHE_MAX_AGE_MS = 3 * 60 * 60 * 1000L // 3 giờ
        // Vị trí mặc định khi máy hoàn toàn không lấy được vị trí (máy tính
        // bảng chỉ có Wi-Fi, chưa từng định vị): nhà user ở Cà Mau.
        private const val DEFAULT_LAT = 9.176
        private const val DEFAULT_LON = 105.152
    }

    /**
     * Chạy trên thread nền — lấy vị trí, gọi Open-Meteo, cache lại.
     *
     * Sửa lỗi 02/12/2026: bản trước chỉ đọc vị trí lưu sẵn (last-known).
     * Trên máy chưa từng định vị (vd máy tính bảng Wi-Fi) thì last-known
     * luôn null nên bấm gửi thời tiết chỉ báo "không lấy được" mà log
     * không nói rõ vì sao. Giờ: last-known -> xin vị trí mới (15 giây)
     * -> vị trí lần trước -> mặc định Cà Mau, mỗi bước đều ghi log.
     */
    fun fetch(): WeatherData? {
        var location = lastKnownLocation()
        if (location != null) {
            onLog("Dùng vị trí lưu sẵn (${location.latitude}, ${location.longitude})")
        } else {
            onLog("Không có vị trí lưu sẵn — đang xin vị trí mới (tối đa 15 giây)…")
            location = freshLocation()
            if (location != null) {
                onLog("Lấy được vị trí mới (${location.latitude}, ${location.longitude})")
            }
        }
        if (location == null) {
            val saved = savedLatLon()
            if (saved != null) {
                onLog("Không lấy được vị trí — dùng vị trí lần trước (${saved.first}, ${saved.second})")
                location = Location("saved").apply {
                    latitude = saved.first
                    longitude = saved.second
                }
            }
        }
        if (location == null) {
            onLog("Không lấy được vị trí — dùng vị trí mặc định Cà Mau")
            location = Location("default").apply {
                latitude = DEFAULT_LAT
                longitude = DEFAULT_LON
            }
        }
        val city = cityName(location.latitude, location.longitude)
        return try {
            val data = fetchFromNetwork(location.latitude, location.longitude, city)
            if (data != null) {
                saveCache(data, location.latitude, location.longitude)
                data
            } else {
                // Mạng trả lỗi: dùng cache còn hạn thay vì trả null; hết cache
                // còn hạn thì dùng cả thời tiết cũ — còn hơn không có gì gửi
                // lên đồng hồ (log ghi rõ là dữ liệu cũ).
                onLog("Open-Meteo không trả dữ liệu — dùng thời tiết đã lưu (nếu còn hạn)")
                loadCache() ?: loadExpiredCache()
            }
        } catch (e: Exception) {
            onLog("Lấy thời tiết lỗi mạng: ${e.javaClass.simpleName}: ${e.message}")
            loadCache() ?: loadExpiredCache()
        }
    }

    /** Tên vị trí lần lấy thời tiết trước (đọc từ cache), null nếu chưa từng lấy. */
    fun cachedLocationName(): String? {
        val jsonStr = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("data", null) ?: return null
        return try {
            JSONObject(jsonStr).optString("city").takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    private fun lastKnownLocation(): Location? {
        if (!hasLocationPermission()) {
            onLog("Chưa cấp quyền vị trí cho app")
            return null
        }
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val candidates = listOfNotNull(
            runCatching { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) }.getOrNull(),
            runCatching { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull(),
            runCatching { lm.getLastKnownLocation(LocationManager.PASSIVE_PROVIDER) }.getOrNull()
        )
        // Vị trí mới nhất; bỏ vị trí quá cũ (> 1 ngày) vì có thể là vị trí giả
        return candidates.maxByOrNull { it.time }
            ?.takeIf { System.currentTimeMillis() - it.time < 24 * 60 * 60 * 1000L }
    }

    /** Xin 1 vị trí mới từ hệ thống, chờ tối đa timeoutMs. */
    private fun freshLocation(timeoutMs: Long = 15_000): Location? {
        if (!hasLocationPermission()) return null
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val latch = CountDownLatch(1)
        var result: Location? = null
        val listener = LocationListener { loc ->
            if (result == null) result = loc
            latch.countDown()
        }
        try {
            val criteria = Criteria().apply {
                accuracy = Criteria.ACCURACY_COARSE
                powerRequirement = Criteria.POWER_LOW
            }
            lm.requestSingleUpdate(criteria, listener, Looper.getMainLooper())
        } catch (e: Exception) {
            onLog("Xin vị trí mới lỗi: ${e.javaClass.simpleName}: ${e.message}")
            return null
        }
        latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        lm.removeUpdates(listener)
        if (result == null) onLog("Hết 15 giây vẫn không có vị trí mới (GPS/Wi-Fi chưa định vị được)")
        return result
    }

    /** Vĩ độ/kinh độ lần lấy thời tiết trước (kể cả khi thời tiết đã hết hạn). */
    private fun savedLatLon(): Pair<Double, Double>? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.contains("lat") || !prefs.contains("lon")) return null
        return prefs.getFloat("lat", 0f).toDouble() to prefs.getFloat("lon", 0f).toDouble()
    }

    @Suppress("DEPRECATION")
    private fun cityName(lat: Double, lon: Double): String {
        return try {
            val geocoder = Geocoder(context, Locale("vi"))
            val addresses = geocoder.getFromLocation(lat, lon, 1)
            val a = addresses?.firstOrNull()
            a?.locality ?: a?.subAdminArea ?: a?.adminArea ?: "Vị trí hiện tại"
        } catch (_: Exception) {
            "Vị trí hiện tại"
        }
    }

    private fun fetchFromNetwork(lat: Double, lon: Double, city: String): WeatherData? {
        val urlStr = "https://api.open-meteo.com/v1/forecast" +
            "?latitude=$lat&longitude=$lon" +
            "&current=temperature_2m,relative_humidity_2m,weather_code,wind_speed_10m,wind_direction_10m,surface_pressure" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min,sunrise,sunset" +
            "&forecast_days=6&timezone=auto"
        // Ghi lại URL đầy đủ để chẩn đoán: mở link này trên trình duyệt sẽ
        // thấy đúng lỗi mà Open-Meteo trả (trước đây chỉ log mã HTTP).
        onLog("Gọi Open-Meteo: $urlStr")
        val (data, code) = getForecast(urlStr, city)
        if (data != null) return data
        // Chỉ thử lại khi 400 (có thể do 1 tham số nào đó); 429 là hết hạn mức
        // ngày, thử lại cũng lỗi y vậy nên đừng tốn lượt.
        if (code == 400) {
            onLog("Thử lại với tham số tối thiểu…")
            val minimalUrl = "https://api.open-meteo.com/v1/forecast" +
                "?latitude=$lat&longitude=$lon" +
                "&current=temperature_2m,weather_code" +
                "&daily=weather_code,temperature_2m_max,temperature_2m_min" +
                "&forecast_days=6&timezone=auto"
            return getForecast(minimalUrl, city).first
        }
        return null
    }

    /** Gọi 1 URL Open-Meteo, trả (dữ liệu, mã HTTP) + ghi log chi tiết khi lỗi. */
    private fun getForecast(urlStr: String, city: String): Pair<WeatherData?, Int> {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 10_000
            requestMethod = "GET"
        }
        try {
            val code = conn.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                val body = try {
                    conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                } catch (_: Exception) {
                    ""
                }.take(300)
                if (code == 429) {
                    onLog("Open-Meteo trả HTTP 429 — hết hạn mức ngày (10.000 lượt/IP/ngày, IP mạng di động dùng chung nên dễ hết), thử lại ngày mai")
                } else {
                    onLog("Open-Meteo trả HTTP $code: $body")
                }
                return null to code
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            return parse(body, city) to code
        } finally {
            conn.disconnect()
        }
    }

    private fun parse(body: String, city: String): WeatherData? {
        val root = JSONObject(body)
        val current = root.optJSONObject("current") ?: return null
        val dailyObj = root.optJSONObject("daily") ?: return null
        val times = dailyObj.optJSONArray("time") ?: return null
        val codes = dailyObj.optJSONArray("weather_code") ?: return null
        val maxs = dailyObj.optJSONArray("temperature_2m_max") ?: return null
        val mins = dailyObj.optJSONArray("temperature_2m_min") ?: return null
        val sunrises = dailyObj.optJSONArray("sunrise")
        val sunsets = dailyObj.optJSONArray("sunset")

        val daily = ArrayList<DailyForecast>()
        for (i in 0 until minOf(6, times.length())) {
            val sunriseRaw = sunrises?.optString(i).orEmpty()
            val sunsetRaw = sunsets?.optString(i).orEmpty()
            daily.add(
                DailyForecast(
                    date = times.optString(i),
                    conditionWmo = codes.optInt(i),
                    minC = mins.optDouble(i).toInt(),
                    maxC = maxs.optDouble(i).toInt(),
                    sunriseIso = isoLocalToOffset(sunriseRaw),
                    sunsetIso = isoLocalToOffset(sunsetRaw)
                )
            )
        }
        return WeatherData(
            locationName = city,
            temperatureC = current.optDouble("temperature_2m").toInt(),
            humidity = current.optInt("relative_humidity_2m"),
            conditionWmo = current.optInt("weather_code"),
            windKmh = current.optDouble("wind_speed_10m"),
            windDirectionDeg = current.optInt("wind_direction_10m"),
            pressureHpa = current.optDouble("surface_pressure"),
            fetchedAtMs = System.currentTimeMillis(),
            daily = daily
        )
    }

    /** "2026-12-02T05:48" (giờ địa phương, không múi giờ) -> "...T05:48:00+07:00" */
    private fun isoLocalToOffset(raw: String): String {
        if (raw.isEmpty()) return ""
        return try {
            val parsed = SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.US).parse(raw)
                ?: return ""
            formatIsoWithOffset(parsed.time)
        } catch (_: Exception) {
            ""
        }
    }

    private fun saveCache(data: WeatherData, lat: Double, lon: Double) {
        // Lưu gọn bằng JSON tự build (tránh thêm thư viện serialize)
        val dailyJson = data.daily.joinToString(",") {
            """{"d":"${it.date}","c":${it.conditionWmo},"mn":${it.minC},"mx":${it.maxC},"sr":"${it.sunriseIso}","ss":"${it.sunsetIso}"}"""
        }
        val json = """{"city":"${data.locationName.replace("\"", "")}","t":${data.temperatureC},"h":${data.humidity},"c":${data.conditionWmo},"w":${data.windKmh},"wd":${data.windDirectionDeg},"p":${data.pressureHpa},"at":${data.fetchedAtMs},"lat":$lat,"lon":$lon,"daily":[$dailyJson]}"""
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("data", json)
            .putFloat("lat", lat.toFloat())
            .putFloat("lon", lon.toFloat())
            .apply()
    }

    private fun loadCache(): WeatherData? {
        val jsonStr = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("data", null) ?: return null
        return try {
            val j = JSONObject(jsonStr)
            if (System.currentTimeMillis() - j.optLong("at") > CACHE_MAX_AGE_MS) return null
            parseCached(j)
        } catch (_: Exception) {
            null
        }
    }

    /** Dùng cả thời tiết đã quá hạn 3 giờ — còn hơn không có gì gửi lên đồng hồ. */
    private fun loadExpiredCache(): WeatherData? {
        val jsonStr = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString("data", null) ?: return null
        return try {
            val j = JSONObject(jsonStr)
            val ageMin = (System.currentTimeMillis() - j.optLong("at")) / 60_000
            onLog("Dùng thời tiết cũ đã lưu ${ageMin} phút trước (đã quá hạn 3 giờ)")
            parseCached(j)
        } catch (_: Exception) {
            null
        }
    }

    private fun parseCached(j: JSONObject): WeatherData {
        val daily = ArrayList<DailyForecast>()
        val arr = j.optJSONArray("daily")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                daily.add(
                    DailyForecast(
                        date = o.optString("d"),
                        conditionWmo = o.optInt("c"),
                        minC = o.optInt("mn"),
                        maxC = o.optInt("mx"),
                        sunriseIso = o.optString("sr"),
                        sunsetIso = o.optString("ss")
                    )
                )
            }
        }
        return WeatherData(
            locationName = j.optString("city"),
            temperatureC = j.optInt("t"),
            humidity = j.optInt("h"),
            conditionWmo = j.optInt("c"),
            windKmh = j.optDouble("w"),
            windDirectionDeg = j.optInt("wd"),
            pressureHpa = j.optDouble("p"),
            fetchedAtMs = j.optLong("at"),
            daily = daily
        )
    }
}
