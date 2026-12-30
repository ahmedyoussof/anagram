package desu.inugram.helpers.update

import android.os.Build
import desu.inugram.helpers.Http
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

internal object GithubReleases {
    private const val REPO = "ahmedyoussof/monogram"
    private const val API = "https://api.github.com/repos/$REPO/releases?per_page=20"
    private const val DOWNLOADS = "https://github.com/$REPO/releases/download/"
    private const val TIMEOUT_MS = 10_000
    private const val DOWNLOAD_TIMEOUT_MS = 30_000

    private val VERSION_CODE_RE = Regex("""<!--\s*versionCode:\s*(\d{1,10})\s*-->""")
    private val BULLET_RE = Regex("""^\s*[-*•–]\s+(.*\S)\s*$""")
    private val SHA256_RE = Regex("""sha256:([0-9a-f]{64})""")

    data class Apk(val id: Long, val name: String, val url: String, val size: Long, val sha256: String)

    data class Release(
        val version: String,
        val versionCode: Int?,
        val beta: Boolean,
        val publishedAt: String,
        val notes: List<String>,
        val apk: Apk?,
    )

    fun fetch(): List<Release> {
        val response = Http.request(
            API,
            headers = mapOf("Accept" to "application/vnd.github+json", "User-Agent" to "MonoGram"),
            connectTimeout = TIMEOUT_MS,
            readTimeout = TIMEOUT_MS,
        )
        if (response.code != 200) throw IOException("GitHub releases: HTTP ${response.code}")
        val entries = JSONArray(response.body)
        return (0 until entries.length()).map(entries::getJSONObject).filterNot { it.optBoolean("draft") }.map(::parse)
    }

    private fun parse(entry: JSONObject): Release {
        val tag = entry.getString("tag_name")
        val body = entry.optString("body")
        return Release(
            version = tag.removePrefix("v"),
            versionCode = VERSION_CODE_RE.find(body)?.groupValues?.get(1)?.toIntOrNull(),
            beta = entry.optBoolean("prerelease"),
            publishedAt = entry.optString("published_at"),
            notes = body.lines().mapNotNull { BULLET_RE.find(it)?.groupValues?.get(1) },
            apk = findApk(entry.optJSONArray("assets") ?: JSONArray(), tag),
        )
    }

    private fun findApk(assets: JSONArray, tag: String): Apk? {
        val expected = if ("arm64-v8a" in Build.SUPPORTED_64_BIT_ABIS) "monogram-$tag.apk" else "monogram-$tag-armeabi-v7a.apk"
        val asset = (0 until assets.length()).map(assets::getJSONObject).firstOrNull { it.optString("name") == expected } ?: return null
        val url = asset.optString("browser_download_url")
        val sha256 = SHA256_RE.matchEntire(asset.optString("digest"))?.groupValues?.get(1) ?: return null
        if (!url.startsWith(DOWNLOADS)) return null
        return Apk(asset.getLong("id"), expected, url, asset.getLong("size"), sha256)
    }

    fun download(apk: Apk, target: File, cancellation: Http.Cancellation, onProgress: (Long) -> Unit) {
        val part = File(target.path + ".part")
        val conn = URL(apk.url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = DOWNLOAD_TIMEOUT_MS
            conn.readTimeout = DOWNLOAD_TIMEOUT_MS
            conn.setRequestProperty("User-Agent", "MonoGram")
            cancellation.attach(conn)
            if (conn.responseCode != 200) throw IOException("APK download: HTTP ${conn.responseCode}")
            val digest = MessageDigest.getInstance("SHA-256")
            var loaded = 0L
            conn.inputStream.use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        cancellation.checkActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        loaded += count
                        if (loaded > apk.size) throw IOException("APK is larger than the release says")
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                        onProgress(loaded)
                    }
                }
            }
            val actual = digest.digest().joinToString("") { "%02x".format(it) }
            if (loaded != apk.size || actual != apk.sha256) throw IOException("APK checksum mismatch")
            target.delete()
            if (!part.renameTo(target)) throw IOException("Could not store the APK")
        } finally {
            part.delete()
            cancellation.detach(conn)
            conn.disconnect()
        }
    }
}
