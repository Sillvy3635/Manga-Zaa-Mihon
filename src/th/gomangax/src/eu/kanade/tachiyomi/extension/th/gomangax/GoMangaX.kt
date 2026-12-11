package eu.kanade.tachiyomi.extension.th.gomangax

import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import java.util.concurrent.TimeUnit
import kotlin.time.Duration.Companion.seconds

@Source
abstract class GoMangaX : KeiSource() {

    protected override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(90, TimeUnit.SECONDS)
        .rateLimit(permits = 2, period = 1.seconds)

    override suspend fun getPopularManga(page: Int): MangasPage = getMangaList(page, "popular")

    override suspend fun getLatestUpdates(page: Int): MangasPage = getMangaList(page, "update")

    private suspend fun getMangaList(page: Int, order: String): MangasPage {
        val url = "$baseUrl/manga/".toHttpUrl().newBuilder()
            .addQueryParameter("order", order)
            .addQueryParameter("page", page.toString())
            .build()
        return parseMangaList(client.get(url, headers).asJsoup())
    }

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val path = if (page == 1) "/" else "/page/$page/"
        val url = "$baseUrl$path".toHttpUrl().newBuilder()
            .addQueryParameter("s", query)
            .build()
        return parseMangaList(client.get(url, headers).asJsoup())
    }

    private fun parseMangaList(document: Document): MangasPage {
        val mangas = document.select(".listupd .bs .bsx").mapNotNull { element ->
            val link = element.selectFirst("a[href]") ?: return@mapNotNull null
            val title = element.selectFirst(".tt")?.text()
                ?: link.attr("title").takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            SManga.create().apply {
                this.title = title
                thumbnail_url = element.selectFirst("img")?.imageUrl()
                setUrlWithoutDomain(link.absUrl("href"))
            }
        }
        return MangasPage(mangas, document.selectFirst(".pagination a.next") != null)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host) return null
        val segments = url.pathSegments.filter { it.isNotEmpty() }
        if (segments.size != 1) return null
        val document = client.get(url, headers).asJsoup()
        if (document.selectFirst("#chapterlist") == null) return null
        return parseMangaDetails(document).apply { this.url = url.encodedPath }
    }

    override suspend fun fetchMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        val document = client.get(getMangaUrl(manga), headers).asJsoup()
        val details = parseMangaDetails(document).apply { url = manga.url }
        val chapterList = document.select("#chapterlist li").mapNotNull(::parseChapter)
        return SMangaUpdate(manga = details, chapters = chapterList)
    }

    private fun parseMangaDetails(document: Document) = SManga.create().apply {
        title = document.selectFirst("h1.entry-title")!!.text()
        thumbnail_url = document.selectFirst(".thumb img")?.imageUrl()
        author = document.infoValue("นักเขียน", "Author")
        artist = document.infoValue("นักวาด", "Artist")

        val genres = document.select(".seriestugenre a").map { it.text() }.toMutableList()
        document.infoValue("ประเภท", "Type")?.let(genres::add)
        if (document.selectFirst(".thumb .colored") != null) genres.add("Color")
        genre = genres.distinct().joinToString()

        status = when (document.infoValue("สถานะ", "Status")?.lowercase()) {
            "ongoing", "กำลังดำเนินการ" -> SManga.ONGOING
            "completed", "finished", "จบแล้ว" -> SManga.COMPLETED
            "cancelled", "canceled", "dropped" -> SManga.CANCELLED
            "hiatus", "on hold" -> SManga.ON_HIATUS
            else -> SManga.UNKNOWN
        }

        val summary = document.selectFirst(".entry-content[itemprop=description]")?.text().orEmpty()
        val alternative = document.selectFirst(".seriestualt")?.text()
        description = buildString {
            if (summary.isNotEmpty()) append(summary)
            if (!alternative.isNullOrEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append("ชื่ออื่น: ").append(alternative)
            }
        }.ifEmpty { null }
    }

    private fun parseChapter(element: Element): SChapter? {
        val link = element.selectFirst("a[href]") ?: return null
        val name = element.selectFirst(".chapternum")?.text() ?: return null
        return SChapter.create().apply {
            this.name = name
            chapter_number = element.attr("data-num").toFloatOrNull() ?: -1f
            setUrlWithoutDomain(link.absUrl("href"))
        }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val document = client.get(getChapterUrl(chapter), headers).asJsoup()
        val readerScript = document.select("script").firstOrNull { it.data().contains("ts_reader.run(") }
        if (readerScript != null) {
            val payload = readerScript.data().substringAfter("ts_reader.run(").substringBeforeLast(");")
            val sources = Json.parseToJsonElement(payload).jsonObject["sources"]?.jsonArray
            val images = sources?.firstOrNull()?.jsonObject?.get("images")?.jsonArray.orEmpty()
            if (images.isNotEmpty()) {
                return images.mapIndexed { index, image -> Page(index, imageUrl = image.jsonPrimitive.content) }
            }
        }
        return document.select("#readerarea img[data-src]").mapIndexedNotNull { index, image ->
            image.absUrl("data-src").takeIf { it.isNotEmpty() }?.let { Page(index, imageUrl = it) }
        }
    }

    override fun imageRequest(page: Page) = super.imageRequest(page).newBuilder()
        .header("Referer", "$baseUrl/")
        .build()

    private fun Document.infoValue(vararg labels: String): String? = select(".infotable tr")
        .firstOrNull { row -> labels.any { it.equals(row.selectFirst("td")?.text(), ignoreCase = true) } }
        ?.select("td")
        ?.getOrNull(1)
        ?.text()
        ?.takeIf { it.isNotEmpty() }

    private fun Element.imageUrl(): String? = absUrl("data-src").takeIf { it.isNotEmpty() }
        ?: absUrl("src").takeIf { it.isNotEmpty() }
}
