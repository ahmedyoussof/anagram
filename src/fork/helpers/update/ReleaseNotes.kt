package desu.inugram.helpers.update

import org.telegram.messenger.AndroidUtilities
import org.telegram.messenger.LocaleController
import org.telegram.messenger.Utilities

object ReleaseNotes {
    private const val TTL_MS = 10L * 60 * 1000
    private const val NOTES_LANG = "en"

    data class Release(val date: String, val lines: List<String>, val lang: String)

    private val DATE_RE = Regex("""^(\d{4})-(\d{2})-(\d{2})""")
    private val LINK_RE = Regex("""\[([^\]]+)]\([^)]*\)""")
    private val INLINE_MD_RE = Regex("""\*\*([^*]+)\*\*|\*([^*]+)\*|`([^`]+)`""")

    @Volatile
    private var cache: List<Release>? = null

    @Volatile
    private var cacheAt = 0L

    fun load(callback: (List<Release>?) -> Unit) {
        val cached = cache
        if (cached != null && System.currentTimeMillis() - cacheAt < TTL_MS) {
            callback(cached)
            return
        }
        Utilities.globalQueue.postRunnable {
            val releases = runCatching {
                GithubReleases.fetch().filter { it.notes.isNotEmpty() }
                    .map { Release(formatHeader(it), it.notes.map(::cleanInline), NOTES_LANG) }
            }.getOrNull()
            AndroidUtilities.runOnUIThread {
                if (releases != null) {
                    cache = releases
                    cacheAt = System.currentTimeMillis()
                }
                callback(releases)
            }
        }
    }

    fun currentLang(): String =
        if (LocaleController.getInstance().currentLocale?.language == "uk") "uk" else "en"

    internal fun formatForDialog(notes: List<String>): String = notes.joinToString("\n") { "– ${cleanInline(it)}" }

    private fun formatHeader(release: GithubReleases.Release): String {
        val date = DATE_RE.find(release.publishedAt)?.let { m ->
            "${m.groupValues[3]}.${m.groupValues[2]}.${m.groupValues[1]}"
        }
        return listOfNotNull(release.version, date).joinToString(" · ")
    }

    private fun cleanInline(text: String): String =
        text.replace(LINK_RE, "\$1")
            .replace(INLINE_MD_RE) { m -> m.groupValues[1].ifEmpty { m.groupValues[2].ifEmpty { m.groupValues[3] } } }
            .trim()
}
