package io.legado.app.model.webBook

import android.util.Base64
import android.util.LruCache
import io.legado.app.constant.AppLog
import io.legado.app.data.entities.Book
import io.legado.app.data.entities.BookChapter
import io.legado.app.utils.GSON
import io.legado.app.utils.jsonPath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 起点直连段评适配器。
 * 不依赖 BookSource，也不依赖已经关闭的同人源。
 */
object QidianParagraphComment {

    const val BINDING_PREFIX = "qidian://"

    private const val API_HOST = "https://druidv6.if.qidian.com/argus/api/"
    private const val CATALOG_URL = "https://m.qidian.com/book/%s/catalog/"

    /** H5 分享短链解析接口（与 share-link 页面同源，无需签名） */
    private const val SHARE_SHORT_INFO_URL =
        "https://h5.if.qidian.com/argus/api/v1/bookdetail/getshareshortinfo"

    private val client = OkHttpClient.Builder().build()
    private val catalogCache = HashMap<String, Map<String, String>>()
    private val summaryCache = HashMap<String, Map<Int, Int>>()

    /** 反查结果缓存：key = paragraphId|正文|时间，避免同一评论反复展开时重复翻页 */
    private val reviewIdCache = LruCache<String, String>(64)

    fun isBinding(value: String?): Boolean = value?.startsWith(BINDING_PREFIX) == true

    data class SearchResult(val bookId: String, val name: String, val author: String = "")

    /** 从普通起点书籍链接中提取作品 ID。 */ 
    fun extractBookId(value: String?): String? {
        val text = value?.trim().orEmpty()
        if (text.isEmpty()) return null
        if (text.matches(Regex("\\d+"))) return text

        val decoded = runCatching { URLDecoder.decode(text, "UTF-8") }.getOrDefault(text)
        val patterns = listOf(
            Regex(
                "(?:qidian\\.com|book\\.qidian\\.com|m\\.qidian\\.com)[^\\d]{0,80}(?:info|book)[^\\d]{0,20}(\\d{5,})",
                RegexOption.IGNORE_CASE
            ),
            Regex(
                "/(?:info|book|chapter)/(\\d{5,})(?:/|[?#]|$)",
                RegexOption.IGNORE_CASE
            ),
            Regex(
                "[?&](?:bookId|bookid|bid)=(\\d{5,})",
                RegexOption.IGNORE_CASE
            ),
            Regex(
                """["']?(?:bookId|bookid|book_id|bid)["']?\s*[:=]\s*["']?(\d{5,})""",
                RegexOption.IGNORE_CASE
            )
        )
        return patterns.asSequence()
            .mapNotNull { it.find(decoded)?.groupValues?.getOrNull(1) }
            .firstOrNull()
    }

    /**
     * 解析起点 H5 分享作品链接。
     *
     * share-link?id=... 中的数字是分享链接 ID，不是作品 bookId。
     * 解析流程：
     *   1. GET /argus/api/v1/bookdetail/getshareshortinfo?shortParam=<id>，
     *      取 Data.OriginText（原始分享链接，含 bookId）——share-link 页面为纯静态 SPA，
     *      HTML 内不含 bookId，必须走该接口；
     *   2. 接口失败时兜底：GET share-link 页面并跟随 30x，从落地 URL / Location 提取 bookId；
     *   3. 仍无结果则从响应 HTML 中提取 bookId。
     */
    suspend fun resolveBookId(value: String?): String? = withContext(Dispatchers.IO) {
        // 普通 bookId / 书籍 URL 直接处理，避免无意义的网络请求。
        extractBookId(value)?.let { return@withContext it }

        val text = value?.trim().orEmpty()
        if (text.isEmpty()) return@withContext null

        val shareId = Regex(
            """https?://h5\.if\.qidian\.com/h5/share-link(?:\?|%3F)id=(\d{5,})""",
            RegexOption.IGNORE_CASE
        ).find(text)?.groupValues?.getOrNull(1) ?: return@withContext null

        // 首选官方短链解析接口：share-link 页面本身是纯静态 SPA，HTML 内不含 bookId，
        // 只有该接口返回的 OriginText 才是真正的原始分享链接（携带 bookId）。
        resolveShareShortParam(shareId)?.let { return@withContext it }

        val shareUrl = "https://h5.if.qidian.com/h5/share-link?id=" + shareId

        runCatching {
            val request = Request.Builder()
                .url(shareUrl)
                .header("User-Agent", WEB_USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/json")
                .header("Referer", "https://h5.if.qidian.com/")
                .build()

            // OkHttp 默认跟随重定向；response.request.url 即最终落地 URL。
            client.newCall(request).execute().use { response ->
                val candidates = ArrayList<String>()

                // 最终 URL
                candidates += response.request.url.toString()

                // 兼容没有被 OkHttp 自动消费掉的 Location
                response.header("Location")?.let(candidates::add)

                // 兼容 302 -> 301 -> 最终页面的多级重定向链。
                var previous = response.priorResponse
                while (previous != null) {
                    candidates += previous.request.url.toString()
                    previous.header("Location")?.let(candidates::add)
                    previous = previous.priorResponse
                }

                // 与 Python 工具一致：重定向 URL 都没有 bookId 时，再检查响应 HTML。
                val body = response.body?.string().orEmpty()
                if (body.isNotBlank()) {
                    candidates += body
                    val doc = Jsoup.parse(body)

                    doc.select("meta[content],a[href],link[href]").forEach { element ->
                        element.attr("content")
                            .takeIf { it.isNotBlank() }
                            ?.let(candidates::add)
                        element.attr("href")
                            .takeIf { it.isNotBlank() }
                            ?.let(candidates::add)
                    }

                    doc.select("script").forEach { script ->
                        script.data()
                            .takeIf { it.isNotBlank() }
                            ?.let(candidates::add)
                    }
                }

                candidates.asSequence()
                    .mapNotNull { extractBookId(it) }
                    .firstOrNull()
            }
        }.getOrNull()
    }
    /**
     * 按书名搜索起点作品。
     *
     * 注意：PC 站 https://www.qidian.com/so/<kw> 现在固定返回 202 + 反爬探针脚本（HTML 为空壳），
     * 拿不到任何结果；可用的是移动站搜索结果页，且结果是 SSR 渲染的：
     *   GET https://m.qidian.com/soushu/<kw>.html
     *   <script id="vite-plugin-ssr_pageContext">{"pageProps":{"pageData":{"bookInfo":{"records":[...]}}}}</script>
     * 每条记录含 bid / bName / bAuth，直接解析 JSON 即可，不依赖 CSS 类名（类名带构建 hash，会变）。
     * JSON 缺失时再退回 DOM：结果项是 a[data-bid]，链接形如 //m.qidian.com/chapter/<bid>/0/，
     * 并非旧代码假设的 /info/<id>，这也是此前“只能粘贴链接、搜不到书”的直接原因。
     */
    suspend fun searchBooks(keyword: String): List<SearchResult>? = withContext(Dispatchers.IO) {
        val q = keyword.trim()
        if (q.isEmpty()) return@withContext emptyList()

        // 用户常把「书名 作者」一起粘进来，搜索前先剔除作者后缀再试一次
        val candidates = LinkedHashSet<String>().apply {
            add(q)
            simplifySearchKeyword(q)?.let(::add)
        }

        var reachedServer = false
        for (kw in candidates) {
            for (url in searchUrls(kw)) {
                val body = webGet(url) ?: continue
                reachedServer = true
                val results = parseSearchResults(body)
                if (results.isNotEmpty()) return@withContext results.take(20)
            }
        }
        // null 用于区分「网络不通/被风控」与「确实没有这本书」
        if (reachedServer) emptyList() else null
    }

    private fun searchUrls(keyword: String): List<String> {
        val enc = java.net.URLEncoder.encode(keyword, "UTF-8").replace("+", "%20")
        return listOf(
            "https://m.qidian.com/soushu/$enc.html",
            "https://m.qidian.com/search?kw=$enc"
        )
    }

    /**
     * 归一化搜索词：
     *  - 《我师兄实在太稳健了》→ 我师兄实在太稳健了
     *  - 「我师兄实在太稳健了 言归正传」→ 我师兄实在太稳健了
     * 无法简化时返回 null（避免重复请求）。
     */
    private fun simplifySearchKeyword(keyword: String): String? {
        val raw = keyword.trim()
        var text = raw.trim('《', '》', '“', '”', '"', '「', '」', '\'')
        val cut = text.indexOfFirst {
            it == ' ' || it == '\u3000' || it == '-' || it == '—' || it == '·'
        }
        if (cut >= 2) text = text.substring(0, cut).trim()
        return text.takeIf { it.length >= 2 && it != raw }
    }

    private fun parseSearchResults(body: String): List<SearchResult> {
        fromPageContext(body)?.takeIf { it.isNotEmpty() }?.let { return it }
        return fromSearchHtml(body)
    }

    /** 解析 SSR 注入的搜索结果 JSON（首选，最稳定）。 */
    private fun fromPageContext(body: String): List<SearchResult>? = runCatching {
        val element = Jsoup.parse(body).selectFirst("script#vite-plugin-ssr_pageContext")
            ?: return@runCatching emptyList()
        val json = element.data().ifBlank { element.html() }
        val records = jsonPath.parse(json)
            .read<List<Any?>>("$.pageContext.pageProps.pageData.bookInfo.records[*]")

        records.mapNotNull { raw ->
            val item = raw as? Map<*, *> ?: return@mapNotNull null
            val id = firstString(item, "bid", "bookId", "BookId")
                ?.takeIf { it.matches(Regex("\\d{5,}")) } ?: return@mapNotNull null
            val name = firstString(item, "bName", "bookName", "name") ?: return@mapNotNull null
            val author = firstString(item, "bAuth", "author").orEmpty()
            SearchResult(id, name, author)
        }.distinctBy { it.bookId }
    }.getOrNull()

    /** DOM 兜底：结果项为 a[data-bid]，书名/作者取带固定前缀的类名。 */
    private fun fromSearchHtml(body: String): List<SearchResult> {
        val doc = Jsoup.parse(body)
        val result = LinkedHashMap<String, SearchResult>()
        doc.select("[data-bid]").forEach { node ->
            val id = node.attr("data-bid").trim()
                .takeIf { it.matches(Regex("\\d{5,}")) } ?: return@forEach
            val name = node.selectFirst("[class*=searchBookName]")?.text()?.trim()
                ?: node.attr("title").removeSuffix("在线阅读").trim()
            if (name.isBlank() || name.length > 120) return@forEach
            val author = node.selectFirst("[class*=searchBookAuthor]")?.text()?.trim().orEmpty()
            result.putIfAbsent(id, SearchResult(id, name, author))
        }
        // 极旧版页面兜底：a[href] 里直接带 /info/<id>
        if (result.isEmpty()) {
            doc.select("a[href]").forEach { link ->
                val href = link.attr("href")
                val id = Regex("/(?:info|book)/(\\d{5,})(?:/|[?#]|$)").find(href)
                    ?.groupValues?.getOrNull(1) ?: return@forEach
                val name = link.text().trim()
                if (name.isBlank() || name.length > 120) return@forEach
                result.putIfAbsent(id, SearchResult(id, name, ""))
            }
        }
        return result.values.toList()
    }


    fun bookId(binding: String?): String? {
        if (!isBinding(binding)) return null
        val id = binding!!.removePrefix(BINDING_PREFIX).trim()
        return id.takeIf { it.matches(Regex("\\d+")) }
    }

    suspend fun inject(
        book: Book,
        chapter: BookChapter,
        content: String,
        binding: String? = book.readConfig?.paragraphCommentSource
    ): String {
        // 仅使用已绑定（手动绑定作品 ID）的起点作品，未绑定时不启用段评
        val id = bookId(binding) ?: run {
            AppLog.putReaderDebug("起点直连段评: 未绑定起点作品 ID《" + book.name + "》")
            return content
        }
        val chapterId = resolveChapterId(id, chapter) ?: run {
            AppLog.putReaderDebug("本地书段评: 起点目录未匹配章节《" + chapter.title + "》")
            return content
        }

        val key = id + "|" + chapterId
        val counts = synchronized(summaryCache) { summaryCache[key] }
            ?: fetchSummary(id, chapterId).also {
                if (it.isNotEmpty()) synchronized(summaryCache) { summaryCache[key] = it }
            }

        if (counts.isEmpty()) return content
        return injectBubbles(content, id, chapterId, counts)
    }

    private suspend fun resolveChapterId(bookId: String, chapter: BookChapter): String? {
        val map = synchronized(catalogCache) { catalogCache[bookId] }
            ?: fetchCatalog(bookId).also {
                if (it.isNotEmpty()) synchronized(catalogCache) { catalogCache[bookId] = it }
            }
        if (map.isEmpty()) return null

        val title = normalizeTitle(chapter.title)
        val core = normalizeChapterCore(chapter.title)
        return map[title]
            ?: map["core:" + core]?.takeIf { core.isNotEmpty() }
            ?: chapterNumber(chapter.title)?.let { map["number:" + it] }
            ?: map.entries.elementAtOrNull(chapter.index)?.value
    }

    private suspend fun fetchCatalog(bookId: String): Map<String, String> = withContext(Dispatchers.IO) {
        val body = httpGet(CATALOG_URL.format(bookId)) ?: return@withContext emptyMap()
        runCatching {
            val element = Jsoup.parse(body).selectFirst("#vite-plugin-ssr_pageContext")
                ?: return@runCatching emptyMap<String, String>()
            val pageContext = element.data().ifBlank { element.html() }
            val chapters = jsonPath.parse(pageContext)
                .read<List<Any?>>("$.pageContext.pageProps.pageData.vs[*].cs[*]")

            val map = LinkedHashMap<String, String>()
            val cores = HashMap<String, MutableList<String>>()
            val numbers = HashMap<Int, MutableList<String>>()

            chapters.forEach { raw ->
                val item = raw as? Map<*, *> ?: return@forEach
                val title = firstString(item, "cN", "chapterName", "name", "title") ?: return@forEach
                val id = firstString(item, "id", "chapterId", "chapter_id") ?: return@forEach
                if (!id.matches(Regex("\\d+"))) return@forEach

                val normalized = normalizeTitle(title)
                if (normalized.isNotEmpty()) map[normalized] = id

                val core = normalizeChapterCore(title)
                if (core.isNotEmpty()) cores.getOrPut(core) { ArrayList() }.add(id)
                chapterNumber(title)?.let { numbers.getOrPut(it) { ArrayList() }.add(id) }
            }

            cores.forEach { (key, ids) -> ids.distinct().singleOrNull()?.let { map["core:" + key] = it } }
            numbers.forEach { (key, ids) -> ids.distinct().singleOrNull()?.let { map["number:" + key] = it } }
            map
        }.getOrElse {
            AppLog.put("本地书段评: 起点目录解析失败《" + bookId + "》", it)
            emptyMap()
        }
    }

    private suspend fun fetchSummary(bookId: String, chapterId: String): Map<Int, Int> = withContext(Dispatchers.IO) {
        val params = "bookId=" + urlEncode(bookId) +
            "&chapterId=" + urlEncode(chapterId) +
            "&useImei=0&strategy=3"
        val response = signedGet("v1/chapterreview/getchapterrepagesummary", params)
            ?: return@withContext emptyMap()

        runCatching {
            val list = jsonPath.parse(response)
                .read<List<Any?>>("$.Data.Getparagraphscommentcounts.DataList")
            val result = HashMap<Int, Int>()
            list.forEach { raw ->
                val item = raw as? Map<*, *> ?: return@forEach
                val pid = firstInt(item, "ParagraphId", "paragraphId") ?: return@forEach
                if (pid <= 0) return@forEach
                val count = firstInt(item, "CommentCount", "TextCount", "commentCount", "textCount") ?: 0
                if (count > 0) result[pid] = count
            }
            result
        }.getOrElse {
            AppLog.put("本地书段评: 起点段评汇总解析失败《" + bookId + "/" + chapterId + "》", it)
            emptyMap()
        }
    }

    private fun injectBubbles(
        content: String,
        bookId: String,
        chapterId: String,
        counts: Map<Int, Int>
    ): String {
        if (content.contains("dp:") && content.contains("pclick")) return content

        if (Regex("<p\\b", RegexOption.IGNORE_CASE).containsMatchIn(content)) {
            val regex = Regex("(?is)<p\\b[^>]*>.*?</p>")
            var pid = 0
            return regex.replace(content) { match ->
                val text = match.value
                if (text.replace(Regex("<[^>]+>"), "").trim().isEmpty()) return@replace text
                pid++
                appendBubble(text, bookId, chapterId, pid, counts[pid] ?: 0)
            }
        }

        val lines = content.replace("\r\n", "\n").replace("\r", "\n").split("\n")
        var pid = 0
        return lines.joinToString("\n") { line ->
            if (line.trim().isEmpty()) line
            else {
                pid++
                appendBubble(line, bookId, chapterId, pid, counts[pid] ?: 0)
            }
        }
    }

    private fun appendBubble(
        paragraph: String,
        bookId: String,
        chapterId: String,
        paragraphId: Int,
        count: Int
    ): String {
        if (count <= 0 || paragraph.contains("dp:")) return paragraph

        val pclick = "java.showQidianParagraphComments('" + bookId + "','" + chapterId + "'," + paragraphId + ");"
        // dp: 是阅读器内部段评协议；src 属性和 JSON 不能带反斜杠转义，
        // 否则阅读器的 imgPattern 会提前截断 src，导致整个 img 标签泄漏到正文。
        val option = """{&quot;pclick&quot;:&quot;$pclick&quot;,&quot;status&quot;:&quot;normal&quot;,&quot;displayText&quot;:&quot;$count&quot;}"""
        val bubble = """<img src="dp:$count,$option">"""
        return if (paragraph.contains("</p>", true)) {
            paragraph.replaceFirst(Regex("</p>", RegexOption.IGNORE_CASE), bubble + "</p>")
        } else paragraph + bubble
    }

    private fun firstString(map: Map<*, *>, vararg keys: String): String? {
        for (key in keys) {
            map.entries.firstOrNull {
                it.key?.toString()?.equals(key, true) == true
            }?.value?.toString()?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return null
    }

    private fun firstInt(map: Map<*, *>, vararg keys: String): Int? =
        firstString(map, *keys)?.toIntOrNull()


    /**
     * 段落评论列表。
     *
     * 优先走起点 App 签名接口 v2/chapterreview/getparagraphscomments（type=0）：
     * 文字/图片/语音评论同列表返回，图片评论直接带 ImageDetail/PreImage/ImgInfo，
     * 字段与 ParagraphCommentDialog 的默认解析路径（Id/UserName/UserHeadIcon/AgreeAmount/...）完全对齐。
     *
     * 该签名接口对免费章节返回 Result=0；对 VIP 章节返回 Result=10100（匿名 qimei 无订阅权限），
     * 此时回退移动网页 majax 接口（m.qidian.com/majax/chapterReview/reviewList，随机 CSRF 即可通过）：
     * 文字段评可用，且 reviewId 即网页端 reviewId，可直接用于回复接口；
     * VIP 章图片/语音仍受限（官方接口同样 10100），列表仅提供文字+回复预览。
     *
     * 返回与弹窗约定一致的结构 {"code":0,"data":{"list":[...],"total":N}}，
     * 由 [io.legado.app.ui.widget.dialog.ParagraphCommentDialog] 按 $.data.list / $.data.total 解析。
     */
    fun fetchParagraphReviews(bookId: String, chapterId: String, paragraphId: Int, page: Int, pageSize: Int): String? {
        if (paragraphId <= 0) return null
        val params = "bookId=" + urlEncode(bookId) +
            "&chapterId=" + urlEncode(chapterId) +
            "&paragraphId=" + paragraphId +
            "&pg=" + page +
            "&pz=" + pageSize +
            "&type=0&anchorId=0&from=0"
        val response = signedGet("v2/chapterreview/getparagraphscomments", params)
        val appResult = response?.let { body ->
            runCatching { (jsonPath.parse(body).read<Any>("$.Result") as? Number)?.toInt() }.getOrNull()
        }
        // Result==0（或响应无法解析时按 App 可用处理）→ 免费章走 App 接口全量返回
        if (response != null && appResult != 10100) {
            return runCatching {
                val json = jsonPath.parse(response)
                val list = json.read<List<Any?>>("$.Data.DataList").orEmpty()
                val total = runCatching { (json.read<Any>("$.Data.TotalCount") as? Number)?.toLong() }
                    .getOrNull() ?: -1L
                GSON.toJson(
                    mapOf(
                        "code" to 0,
                        "data" to mapOf(
                            "list" to list,
                            "total" to total
                        )
                    )
                )
            }.getOrElse {
                AppLog.put("起点段评列表解析失败: " + response.take(200), it)
                null
            }
        }
        // Result=10100（VIP 章签名接口被拒）→ 回退移动网页 majax 文字段评
        return majaxReviews(bookId, chapterId, paragraphId, page, pageSize)
    }

    /**
     * 段落评论回复展开。
     *
     * 实测（2026-12）：v2 列表 `DataList[].Id` 与网页端 reviewId 是同一套，
     * 可直接作为签名回复接口的 rootReviewId，因此优先直连；
     * 只有拿不到 id（列表项 Id 为 0）或接口 Result!=0 时，才回退到
     * 「翻 majax 列表 + 正文/时间比对」反查。
     *
     * 返回与弹窗约定一致的结构 {"code":0,"data":{"list":[...],"total":N}}。
     */
    fun fetchParagraphReplies(
        bookId: String,
        chapterId: String,
        paragraphId: Int,
        content: String,
        createTime: Long,
        page: Int,
        pageSize: Int,
        rootReviewId: String? = null
    ): String? {
        if (paragraphId <= 0) return null
        val cacheKey = paragraphId.toString() + "|" + content.trim() + "|" + createTime
        val directId = rootReviewId?.trim()?.takeIf { it.isNotEmpty() }
        // 1) 列表下发的 id 直接可用（实测 v2 列表 Id 与网页 reviewId 同一套），
        //    省掉整轮反查，展开楼中楼基本是秒开。
        if (directId != null) {
            requestReplies(bookId, chapterId, paragraphId, directId, page, pageSize)?.let {
                return it
            }
        }
        // 2) 之前反查过且换了 id 的，直接复用
        val cached = reviewIdCache.get(cacheKey)
        if (cached != null && cached != directId) {
            requestReplies(bookId, chapterId, paragraphId, cached, page, pageSize)?.let {
                return it
            }
        }
        // 3) 兜底：翻 majax 列表按正文+时间反查（列表 id 为 0 或接口拒绝时）
        val resolved = findReviewIdByContent(bookId, chapterId, paragraphId, content, createTime)
            ?: return null
        if (resolved == directId || resolved == cached) return null
        reviewIdCache.put(cacheKey, resolved)
        return requestReplies(bookId, chapterId, paragraphId, resolved, page, pageSize)
    }

    /** 调签名回复接口；Result!=0 或解析失败返回 null，成功（含空列表）返回弹窗约定结构 */
    private fun requestReplies(
        bookId: String,
        chapterId: String,
        paragraphId: Int,
        reviewId: String,
        page: Int,
        pageSize: Int
    ): String? {
        val params = "bookId=" + urlEncode(bookId) +
            "&chapterId=" + urlEncode(chapterId) +
            "&paragraphId=" + paragraphId +
            "&pg=" + page +
            "&pz=" + pageSize +
            "&rootReviewId=" + reviewId +
            "&type=0&scene=0"
        val response = signedGet("v2/chapterreview/getparagraphscommentsreview", params) ?: return null
        return runCatching {
            val json = jsonPath.parse(response)
            val result = runCatching {
                (json.read<Any>("$.Result") as? Number)?.toInt()
            }.getOrNull()
            if (result != null && result != 0) {
                AppLog.put("起点段评回复接口 Result=$result reviewId=$reviewId")
                return@runCatching null
            }
            val list = json.read<List<Any?>>("$.Data.DataList").orEmpty()
            val total = runCatching { (json.read<Any>("$.Data.TotalCount") as? Number)?.toLong() }
                .getOrNull() ?: -1L
            GSON.toJson(
                mapOf(
                    "code" to 0,
                    "data" to mapOf(
                        "list" to list,
                        "total" to total
                    )
                )
            )
        }.getOrElse {
            AppLog.put("起点段评回复解析失败: " + response.take(200), it)
            null
        }
    }

    /**
     * 兼容路径：按「内容 + 创建时间」在 majax 列表里反查网页端 reviewId。
     *
     * 只在直连失败时使用。兼容秒/毫秒两种时间戳（一侧可能是 10 位秒级），
     * 统一归一到毫秒并允许 ±2s 误差，同时用去空白后的正文做兜底匹配。
     */
    private fun findReviewIdByContent(
        bookId: String,
        chapterId: String,
        paragraphId: Int,
        content: String,
        createTime: Long
    ): String? {
        val targetText = normalizeCommentText(content)
        val targetTime = normalizeTs(createTime)
        for (pg in 1..40) {
            val body = majaxGet(
                "chapterReview/reviewList?bookId=" + urlEncode(bookId) +
                    "&chapterId=" + urlEncode(chapterId) +
                    "&page=" + pg +
                    "&pageSize=20" +
                    "&paragraphId=" + paragraphId +
                    "&type=2"
            ) ?: break
            val json = runCatching { jsonPath.parse(body) }.getOrNull() ?: break
            val list = json.read<List<Any?>>("$.data.list").orEmpty()
            if (list.isEmpty()) break
            for (raw in list) {
                val item = raw as? Map<*, *> ?: continue
                val text = normalizeCommentText(firstString(item, "content").orEmpty())
                val time = normalizeTs(
                    firstString(item, "createTime")?.toLongOrNull()
                        ?: (item["createTime"] as? Number)?.toLong()
                        ?: 0L
                )
                val sameTime = targetTime > 0 && time > 0 &&
                    kotlin.math.abs(time - targetTime) <= 2000L
                val sameText = targetText.isNotEmpty() && (
                    text == targetText ||
                        (sameTime && text.take(12) == targetText.take(12)) ||
                        (sameTime && targetText.length >= 8 && text.contains(targetText.take(20))) ||
                        // 两个接口对表情码/占位符的处理不完全一致：同一秒内允许双向包含
                        (sameTime && targetText.length >= 8 && targetText.contains(text.take(20)))
                    )
                if (sameText) {
                    return firstString(item, "reviewId")
                }
            }
            val total = runCatching { (json.read<Any>("$.data.total") as? Number)?.toLong() }
                .getOrNull() ?: -1L
            if (total >= 0 && pg * 20 >= total) break
            // 命中通常发生在第一页；继续翻页时降低请求频率，避免触发风控
            if (pg % 4 == 0) {
                try {
                    Thread.sleep(100)
                } catch (_: InterruptedException) {
                }
            }
        }
        return null
    }

    /** 时间戳归一到毫秒：小于 1e11 视为秒级（majax 可能是 10 位，签名接口是 13 位） */
    private fun normalizeTs(ts: Long): Long =
        if (ts in 1 until 100_000_000_000L) ts * 1000 else ts

    /** 评论正文归一：去 HTML 标签、常见实体与所有空白，仅用于跨接口比对 */
    private fun normalizeCommentText(text: String): String =
        text.replace(Regex("<[^>]+>"), "")
            .replace("&nbsp;", " ")
            .replace("&quot;", "\"")
            .replace("&amp;", "&")
            .replace(Regex("\\s+"), "")
            .trim()

    /**
     * 移动网页 majax 段评列表（免费/VIP 章通用，随机 CSRF 即可通过）。
     * 仅文字段评：majax 对图片评论只返回 hasImage 标记、不下发图片 URL；
     * reviewId 为网页端 id（与回复接口 rootReviewId 同系统）。
     * 转换为弹窗约定结构，并把条目字段映射为弹窗默认解析路径。
     */
    private fun majaxReviews(bookId: String, chapterId: String, paragraphId: Int, page: Int, pageSize: Int): String? =
        runCatching {
            val body = majaxGet(
                "chapterReview/reviewList?bookId=" + urlEncode(bookId) +
                    "&chapterId=" + urlEncode(chapterId) +
                    "&page=" + page +
                    "&pageSize=" + pageSize +
                    "&paragraphId=" + paragraphId +
                    "&type=2"
            ) ?: return@runCatching null
            val json = jsonPath.parse(body)
            val list = json.read<List<Any?>>("$.data.list").orEmpty()
            val total = runCatching { (json.read<Any>("$.data.total") as? Number)?.toLong() }
                .getOrNull() ?: -1L
            val converted = list.map { raw ->
                val item = raw as? Map<*, *> ?: return@map raw
                val out = LinkedHashMap<String, Any>()
                item["reviewId"]?.let {
                    out["Id"] = it
                    out["RootReviewId"] = it
                    // 单独暴露网页端 id：App 签名列表的 Id 与它不是一套，不能混用
                    out["WebReviewId"] = it
                }
                item["nickName"]?.let { out["NickName"] = it; out["UserName"] = it }
                item["avatar"]?.let { out["UserHeadIcon"] = it }
                item["content"]?.let { out["Content"] = it }
                item["likeCount"]?.let { out["AgreeAmount"] = it }
                item["createTime"]?.let { out["CreateTime"] = it }
                item["rootReviewReplyCount"]?.let { out["ReviewCount"] = it }
                item["replyList"]?.let { out["ReplyList"] = it }
                item["hasImage"]?.let { out["HasImage"] = it }
                out
            }
            GSON.toJson(
                mapOf(
                    "code" to 0,
                    "data" to mapOf(
                        "list" to converted,
                        "total" to total
                    )
                )
            )
        }.getOrElse {
            AppLog.put("起点段评 majax 回退失败: " + bookId + "/" + chapterId, it)
            null
        }

    /** majax 接口请求：随机 CSRF token 即可通过（无需网页会话） */
    private fun majaxGet(relativePath: String): String? = runCatching {
        val csrf = randomToken(40)
        val url = "https://m.qidian.com/majax/" + relativePath +
            "&_csrfToken=" + urlEncode(csrf)
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", WEB_USER_AGENT)
            .header("Accept", "application/json, text/plain, */*")
            .header("Referer", "https://m.qidian.com/")
            .header("Cookie", "qd_client_id=" + csrf + "; _csrfToken=" + csrf)
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use null
            response.body?.string()
        }
    }.getOrNull()

    private fun randomToken(length: Int): String {
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val random = java.util.Random()
        return buildString { repeat(length) { append(chars[random.nextInt(chars.length)]) } }
    }

    /**
     * 解析起点 H5 分享短链：GET /argus/api/v1/bookdetail/getshareshortinfo?shortParam=<id>。
     * 返回 Data.OriginText 为原始分享链接（形如 magev6.if.qidian.com/h5/share/book?...&bookId=...），
     * 从中提取作品 ID；接口异常或字段缺失时返回 null，由调用方回退到页面重定向解析。
     */
    private fun resolveShareShortParam(shareId: String): String? = runCatching {
        val request = Request.Builder()
            .url(SHARE_SHORT_INFO_URL + "?shortParam=" + urlEncode(shareId))
            .header("User-Agent", WEB_USER_AGENT)
            .header("Accept", "application/json, text/plain, */*")
            .header("Referer", "https://h5.if.qidian.com/")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use null
            val body = response.body?.string().orEmpty()
            if (body.isBlank()) return@use null
            val origin = runCatching {
                jsonPath.parse(body).read<String>("$.Data.OriginText")
            }.getOrNull()
            extractBookId(origin?.takeIf { it.isNotBlank() } ?: body)
        }
    }.getOrNull()

    private fun httpGet(url: String): String? = runCatching {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", USER_AGENT)
            .header("Accept", "application/json,text/html,application/xhtml+xml")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use null
            response.body?.string()
        }
    }.getOrNull()

    /**
     * 以浏览器身份抓取网页。
     * 搜索结果页对 App UA 与浏览器 UA 都返回 SSR 内容，但页面本身是给浏览器用的，
     * 用浏览器 UA + 站内 Referer 更不容易被风控（App UA 命中验证码后会被降级成空壳页）。
     */
    private fun webGet(url: String): String? = runCatching {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", WEB_USER_AGENT)
            .header("Accept", "text/html,application/xhtml+xml,application/json;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .header("Referer", "https://m.qidian.com/")
            .build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use null
            response.body?.string()
        }
    }.getOrNull()

    private fun signedGet(apiPath: String, params: String): String? = runCatching {
        val device = device()
        val time = System.currentTimeMillis().toString()
        val sorted = params.split("&").sorted().joinToString("&")

        val signRaw = "Rv1rPTnczce|" + time + "|0|" + device.qimei +
            "||||" + md5(sorted.lowercase()) + "|f189adc92b816b3e9da29ea304d4a7e4"
        val sign = tripleDesBase64(signRaw, "{1dYgqE)h9,R)hKqEcv4]k[h", "01234567")

        val infoRaw = device.qimei + "|7.9.378|1080|1184|1000009|10|1|" +
            device.model + "|1436|1000009|4|0|" + time + "|1|" + device.qimei + "|||||0"
        val info = tripleDesBase64(
            infoRaw,
            "0821CAAD409B84020821CAAD",
            "\u0000\u0000\u0000\u0000\u0000\u0000\u0000\u0000"
        )

        val request = Request.Builder()
            .url(API_HOST + apiPath + "?" + sorted)
            .header("QDSign", sign)
            .header("QDInfo", info)
            .header("tstamp", time)
            .header("User-Agent", USER_AGENT)
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return@use null
            response.body?.string()
        }
    }.getOrNull()

    private data class Device(val qimei: String, val model: String)

    private fun device(): Device {
        val prefs = splitties.init.appCtx.getSharedPreferences("qidian_paragraph_comment", 0)
        val saved = prefs.getString("qimei_v2", null)
        if (!saved.isNullOrBlank()) {
            return Device(saved, prefs.getString("model", "PFJM10") ?: "PFJM10")
        }

        val brands = arrayOf("realme", "OPPO", "Xiaomi", "vivo", "HUAWEI", "samsung", "Google", "HONOR")
        val models = arrayOf("RMX3366", "PHY120", "24030PN60C", "V2324A", "ALN-AL10", "SM-S9280", "Pixel 4 XL", "MAA-AN10")
        val index = kotlin.random.Random.nextInt(brands.size)
        val model = models[index]
        val brand = brands[index]
        val now = java.text.SimpleDateFormat("yyyyMMddHHmmssSSS", java.util.Locale.US).apply {
            timeZone = java.util.TimeZone.getTimeZone("GMT+8")
        }.format(java.util.Date())
        val hex = "0123456789abcdef"
        val digits = "0123456789"
        val mac = buildString {
            repeat(6) {
                if (it > 0) append(":")
                append(hex[kotlin.random.Random.nextInt(hex.length)])
                append(hex[kotlin.random.Random.nextInt(hex.length)])
            }
            repeat(6) { append(digits[kotlin.random.Random.nextInt(digits.length)]) }
        }
        val qimei = now + mac

        prefs.edit()
            .putString("qimei_v2", qimei)
            .putString("model", model)
            .putString("brand", brand)
            .apply()
        return Device(qimei, model)
    }

    private fun tripleDesBase64(raw: String, key: String, iv: String): String {
        val cipher = Cipher.getInstance("DESede/CBC/PKCS5Padding")
        cipher.init(
            Cipher.ENCRYPT_MODE,
            SecretKeySpec(key.toByteArray(StandardCharsets.UTF_8), "DESede"),
            IvParameterSpec(iv.toByteArray(StandardCharsets.ISO_8859_1))
        )
        return Base64.encodeToString(
            cipher.doFinal(raw.toByteArray(StandardCharsets.UTF_8)),
            Base64.NO_WRAP
        )
    }

    private fun md5(value: String): String =
        MessageDigest.getInstance("MD5")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun urlEncode(value: String): String =
        java.net.URLEncoder.encode(value, "UTF-8")

    private fun normalizeTitle(title: String): String {
        val sb = StringBuilder(title.length)
        title.forEach { c ->
            when {
                c == ' ' || c == '\u3000' || c == '\t' -> Unit
                c in "《》（）()【】〔〕「」『』" -> Unit
                c in '\uFF10'..'\uFF19' -> sb.append(c - 0xFEE0)
                c in '\uFF21'..'\uFF3A' -> sb.append(c - 0xFEE0)
                c in '\uFF41'..'\uFF5A' -> sb.append(c - 0xFEE0)
                c == '：' -> sb.append(':')
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    private fun normalizeChapterCore(title: String): String {
        var value = normalizeTitle(title)
        value = value.replace(Regex("""^(?:第)?[0-9]+章""", RegexOption.IGNORE_CASE), "")
        value = value.replace(Regex("""^chapter[0-9]+""", RegexOption.IGNORE_CASE), "")
        return value.trim(':', '-', '_', '·', '.', '。')
    }

    private fun chapterNumber(title: String): Int? {
        val normalized = normalizeTitle(title)
        return Regex("""(?:^|[^0-9])(?:第)?([0-9]+)章(?:$|[^0-9])""")
            .find(normalized)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""(?:^|[^a-z0-9])chapter([0-9]+)(?:$|[^a-z0-9])""", RegexOption.IGNORE_CASE)
                .find(normalized)?.groupValues?.get(1)?.toIntOrNull()
    }

    private const val USER_AGENT =
        "Mozilla/mobile QDReaderAndroid/7.9.378/1436/1000009/Android"

    /** m.qidian.com/majax 为网页接口，需要浏览器 UA */
    private const val WEB_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
}
