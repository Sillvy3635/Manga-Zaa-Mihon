package eu.kanade.tachiyomi.extension.th.ntrnaja

import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.util.asJsoup
import keiyoushi.annotation.Source
import keiyoushi.network.get
import keiyoushi.network.post
import keiyoushi.network.rateLimit
import keiyoushi.source.KeiSource
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import java.io.IOException
import kotlin.time.Duration.Companion.seconds

@Source
abstract class NtrNaja : KeiSource() {
    protected override fun OkHttpClient.Builder.configureClient() = rateLimit(permits = 2, period = 1.seconds)

    override suspend fun getPopularManga(page: Int) = listing(page, "views")

    override suspend fun getLatestUpdates(page: Int) = listing(page, "update")

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList) = listing(page, "update", query)

    private suspend fun ajax(body: FormBody): JsonObject {
        val json = client.post("$baseUrl/wp-admin/admin-ajax.php", headers, body).use {
            Json.parseToJsonElement(it.body.string()).jsonObject
        }
        if (!json.getValue("success").jsonPrimitive.boolean) throw IOException("โหลดข้อมูลเพิ่มเติมจาก NTRnaja ไม่สำเร็จ")
        return json.getValue("data").jsonObject
    }

    private fun JsonObject.fragment() = Jsoup.parseBodyFragment(getValue("html").jsonPrimitive.content, "$baseUrl/")

    private suspend fun listing(page: Int, sort: String, query: String = ""): MangasPage {
        val url = "$baseUrl/manga/".toHttpUrl().newBuilder().addQueryParameter("sort", sort)
        if (query.isNotBlank()) url.addQueryParameter("q", query)
        val doc = client.get(url.build(), headers).asJsoup()
        if (page == 1) return cards(doc, doc.selectFirst("[data-ntr-more]") != null)
        val root = doc.selectFirst(".ntr-genre-wrap") ?: throw IOException("ไม่พบคลังมังงะ")
        val form = FormBody.Builder()
            .add("action", "ntr_genre_grid_more")
            .add("nonce", root.attr("data-nonce"))
            .add("archive", root.attr("data-archive"))
            .add("page", page.toString())
            .add("sort", sort)
        if (query.isNotBlank()) form.add("q", query)
        val data = ajax(form.build())
        return cards(data.fragment(), data.getValue("has_more").jsonPrimitive.boolean)
    }

    private fun cards(doc: Document, more: Boolean) = MangasPage(
        doc.select("a.ntr-genre-card[href]").map { card ->
            SManga.create().apply {
                title = card.select(".ntr-genre-card__title").text()
                thumbnail_url = card.selectFirst("img")?.absUrl("src")
                setUrlWithoutDomain(card.absUrl("href"))
            }
        },
        more,
    )

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        if (url.host != baseUrl.toHttpUrl().host || !url.encodedPath.matches(Regex("/manga/[^/]+/?"))) return null
        return details(client.get(baseUrl + url.encodedPath, headers).asJsoup(), url.encodedPath)
    }

    private fun details(doc: Document, path: String) = SManga.create().apply {
        url = path
        title = doc.selectFirst(".ss-title")?.text() ?: throw IOException("ไม่พบข้อมูลเรื่อง")
        thumbnail_url = doc.selectFirst(".ss-cover img")?.absUrl("src")
        description = doc.selectFirst(".ss-summary__content")?.text()
        fun field(label: String) = doc.select(".ss-info .ss-card").firstOrNull { it.select("b").text() == label }
            ?.selectFirst("div")?.text()?.takeUnless { it == "—" }
        author = field("ผู้แต่ง")
        artist = field("ผู้วาด")
        status = when (field("สถานะ")) {
            "กำลังเผยแพร่" -> SManga.ONGOING
            "จบแล้ว" -> SManga.COMPLETED
            else -> SManga.UNKNOWN
        }
    }

    override suspend fun fetchMangaUpdate(manga: SManga, chapters: List<SChapter>, fetchDetails: Boolean, fetchChapters: Boolean): SMangaUpdate {
        val doc = client.get(getMangaUrl(manga), headers).asJsoup()
        val rows = doc.select("li.ss-ch")
        if (fetchChapters) {
            val config = Json.parseToJsonElement(doc.select("main.ntr-series").attr("data-cfg")).jsonObject
            var offset = config.getValue("loaded").jsonPrimitive.int
            val total = config.getValue("total").jsonPrimitive.int
            while (offset < total) {
                val data = ajax(
                    FormBody.Builder()
                        .add("action", "ntr_series_v4_more_chapters")
                        .add("manga_id", config.getValue("mangaId").jsonPrimitive.content)
                        .add("offset", offset.toString())
                        .add("limit", config.getValue("batch").jsonPrimitive.content)
                        .add("order", "desc")
                        .build(),
                )
                val next = data.getValue("nextOffset").jsonPrimitive.int
                if (next <= offset) throw IOException("โหลดรายการตอนไม่ครบ")
                rows.addAll(data.fragment().select("li.ss-ch"))
                offset = next
            }
        }
        val available = rows.filter { it.selectFirst(".ss-coin") == null }.mapNotNull { row ->
            val link = row.selectFirst("a[href]") ?: return@mapNotNull null
            SChapter.create().apply {
                name = row.select(".ss-ch-title").text()
                chapter_number = name.removePrefix("ตอนที่").trim().toFloatOrNull() ?: -1f
                setUrlWithoutDomain(link.absUrl("href"))
            }
        }
        return SMangaUpdate(manga = details(doc, manga.url), chapters = if (fetchChapters) available else chapters)
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        val doc = client.get(getChapterUrl(chapter), headers).asJsoup()
        val script = doc.select("script").firstOrNull { "var chapter_preloaded_images" in it.data() }
            ?: throw IOException("ไม่พบภาพของตอนนี้ใน NTRnaja")
        val array = script.data().substringAfter("var chapter_preloaded_images").substringAfter("=").substringBefore("]") + "]"
        return Json.parseToJsonElement(array.trim()).jsonArray.mapIndexed { index, image ->
            Page(index, imageUrl = image.jsonPrimitive.content)
        }
    }
}
