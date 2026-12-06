package com.applemusic.android.apple

import android.util.Base64
import com.applemusic.android.net.Http
import com.applemusic.android.util.ChineseText
import com.applemusic.android.util.Logx
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

/**
 * Apple Music API 客户端 —— 对应鸿蒙版 `AppleApi.ets`（全项目最核心的一个文件）。
 *
 *  1) 认证：developer token（从 music.apple.com 首页的 index.js 里正则抓 JWT）
 *           + media-user-token（WebView 登录后从 cookie 抓，代表「你的账号身份」）
 *  2) 请求：统一走 ampGet()，头是 Origin + Chrome UA + Bearer + Cookie
 *  3) 资料库：/v1/me/library/{songs,albums,playlists,artists}（分页）
 *  4) 目录：/v1/catalog/{storefront}/{search,songs,albums,artists}
 *  5) 播放：getWebPlayback() 拿资产清单 → getPlayAssets() 拿 HLS + license 服务器
 *  6) 字节流：getBytes() 支持 Range（HLS 分片按字节区间拉）
 *
 * ⚠ dev token 靠正则抓前端资源，Apple 换前端结构就失效（表现为所有接口 401），
 *   此时更新 `refreshDeveloperToken()` 里的正则即可。
 */
class AppleApi(private val prefs: TokenStore) {

    companion object {
        private const val TAG = "AppleApi"
        private const val UA = AppleConst.UA
    }

    data class StationProbeResponse(
        val path: String,
        val statusCode: Int,
        val body: String
    )

    class FavoritePlaylistNotFoundException(
        val playlists: List<ApplePlaylist>
    ) : IllegalStateException(
        buildString {
            append("Apple Music 返回了 ${playlists.size} 个资料库歌单，但没有识别到 Favorite Songs")
            val names = playlists.map { it.name.trim() }.filter(String::isNotBlank)
            if (names.isNotEmpty()) {
                append("。歌单名称：")
                append(names.take(20).joinToString("、"))
                if (names.size > 20) append(" 等（共 ${names.size} 个有名称的歌单）")
            }
        }
    )

    @Volatile
    var devToken: String = ""
        private set

    @Volatile
    var userToken: String = ""
        private set

    @Volatile
    var storefront: String = "cn"
        private set

    private val devTokenLock = Any()

    /** 当任意接口响应中解析到歌曲的 `inFavorites` / `personalRating` 状态时自动回调（被动收割，零额外请求）。 */
    @Volatile
    var onSongFavoritesObserved: ((Map<String, Boolean>) -> Unit)? = null

    /** 是否已具备调用条件（统一 >= 50 长度标准）。 */
    fun isAuthorized(): Boolean = userToken.trim().length >= 50

    fun hasDeveloperToken(): Boolean = devToken.length > 50 && !isJwtExpired(devToken)

    fun effectiveStorefront(): String {
        val sf = storefront.trim().lowercase(Locale.ROOT)
        return if (sf.matches(Regex("[a-z]{2}"))) sf else "cn"
    }

    /** 目录艺人 ID 为纯数字 adamId；资料库艺人 ID 形如 r.xxx，不可直接用于目录艺人接口。 */
    fun isCatalogArtistId(id: String): Boolean =
        id.isNotBlank() && id.all { it in '0'..'9' }

    /** 目录专辑 ID 为纯数字 adamId；资料库专辑 ID 形如 l.xxx。 */
    fun isCatalogAlbumId(id: String): Boolean =
        id.isNotBlank() && id.all { it in '0'..'9' }

    // ─────────────────────────── 认证 ───────────────────────────

    /** 从本地偏好恢复登录态。 */
    fun restore() {
        devToken = prefs.getString("developer_token", "").trim()
        userToken = prefs.getString("media_user_token", "").trim()
        val savedSf = prefs.getString("storefront", "cn").trim().lowercase(Locale.ROOT)
        storefront = if (savedSf.matches(Regex("[a-z]{2}"))) savedSf else "cn"
        Logx.i(TAG, "restore: dev=${devToken.length} user=${userToken.length} sf=$storefront")
    }

    /** 持久化 token（自动 trim，且空值绝不清空错误状态或已有凭据；退出请显式调用 logout）。 */
    fun persist(userToken: String) {
        val clean = userToken.trim()
        this.userToken = clean
        if (devToken.isNotEmpty()) {
            prefs.putString("developer_token", devToken)
        }
        if (clean.length >= 50) {
            prefs.putString("media_user_token", clean)
        }
        prefs.putString("storefront", effectiveStorefront())
    }

    /** 退出登录并清理关联账号的歌单与区服缓存。 */
    fun logout() {
        userToken = ""
        storefront = "cn"
        prefs.remove("media_user_token")
        prefs.remove("favorite_playlist_id")
        prefs.remove("storefront")
    }

    /**
     * 线程安全刷新 developer token（支持单/双引号 JWT 与强制刷新）。
     */
    fun refreshDeveloperToken(force: Boolean = false): String {
        val beforeToken = devToken
        synchronized(devTokenLock) {
            if (!force && hasDeveloperToken()) return devToken
            if (force && devToken.isNotEmpty() && devToken != beforeToken && !isJwtExpired(devToken)) {
                return devToken
            }
            val home = Http.getText(AppleConst.HOME + "/us/browse", headers(false), 25000)
            val m = Regex("/assets/index[~-][^/\"']+\\.js").find(home)
                ?: throw RuntimeException("首页未找到 index.js（Apple 可能改了结构）")
            val js = Http.getText(AppleConst.HOME + m.value, headers(false), 25000)
            val tok = Regex("['\"](eyJ[A-Za-z0-9\\-_]+\\.eyJ[A-Za-z0-9\\-_]+\\.[A-Za-z0-9\\-_]+)['\"]").find(js)
                ?: throw RuntimeException("index.js 中未找到 developer token")
            devToken = tok.groupValues[1]
            prefs.putString("developer_token", devToken)
            Logx.i(TAG, "developer token refreshed, len=${devToken.length}")
            return devToken
        }
    }

    private fun isJwtExpired(jwt: String): Boolean {
        return try {
            val parts = jwt.split('.')
            if (parts.size < 2) return false
            val payloadBytes = Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
            val expSec = JSONObject(String(payloadBytes, Charsets.UTF_8)).optLong("exp", 0L)
            if (expSec <= 0L) false else (System.currentTimeMillis() / 1000L) >= (expSec - 300L)
        } catch (_: Throwable) {
            false
        }
    }

    /** 确保 developer token 就绪（缺失或已过期时刷新）。 */
    fun ensureReady() {
        if (!hasDeveloperToken()) refreshDeveloperToken(force = false)
    }

    /** 从 WebView cookie 中提取 media-user-token（自动 trim，长度 >= 50）。 */
    fun extractUserToken(cookie: String): String {
        val m = Regex("media-user-token=([^;\\s]+)").find(cookie) ?: return ""
        val v = m.groupValues[1].trim()
        return if (v.length >= 50) v else ""
    }

    // ─────────────────────────── HTTP ───────────────────────────

    private fun headers(withAuth: Boolean): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        h["Origin"] = AppleConst.HOME
        h["User-Agent"] = UA
        if (withAuth) {
            h["Authorization"] = "Bearer $devToken"
            h["Cookie"] = "media-user-token=$userToken"
        }
        return h
    }

    /** 媒体 CDN 分片下载用最小请求头（不向外部 CDN 泄漏账号令牌）。 */
    fun mediaHeaders(): Map<String, String> = mapOf(
        "Origin" to AppleConst.HOME,
        "User-Agent" to UA
    )

    /** license 请求用的 headers（兼容 Apple Widevine 鉴权头）。 */
    fun licenseHeaders(): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        h["authorization"] = "Bearer $devToken"
        h["origin"] = "https://music.apple.com"
        h["referer"] = "https://music.apple.com/"
        h["cookie"] = "media-user-token=$userToken"
        h["x-apple-music-user-token"] = userToken
        h["content-type"] = "application/json"
        h["accept"] = "application/json"
        return h
    }

    private fun ampRequest(
        path: String,
        method: String = "GET",
        extraHeaders: Map<String, String> = emptyMap(),
        body: ByteArray? = null,
        readTimeoutMs: Int = 30000
    ): Http.Response {
        ensureReady()
        val url = if (path.startsWith("http://") || path.startsWith("https://")) path else AppleConst.AMP + path
        fun buildHeaders(): Map<String, String> = LinkedHashMap(headers(true)).apply { putAll(extraHeaders) }

        var r = Http.request(url, method, buildHeaders(), body, 15000, readTimeoutMs)
        if (r.code == 401) {
            Logx.w(TAG, "$method $path -> HTTP 401，刷新 developer token 并重试一次")
            try {
                refreshDeveloperToken(force = true)
                r = Http.request(url, method, buildHeaders(), body, 15000, readTimeoutMs)
            } catch (e: Throwable) {
                Logx.w(TAG, "401 自动刷新 developer token 失败: ${e.message}")
            }
        }
        if (r.code == 401 || r.code == 403) {
            AuthSessionGuard.reportAuthFailure(this, r.code, path)
        }
        return r
    }

    private fun ampGet(path: String): String {
        val r = ampRequest(path, "GET")
        if (r.code != 200) {
            throw RuntimeException("HTTP ${r.code} @ $path body=${r.text.take(200)}")
        }
        return r.text
    }

    /**
     * 优先携带 `extend=inFavorites` 拉取以顺手收割喜爱态；
     * 若某区服/端点对 extend 返回 400，则自动回落不带扩展字段的标准路径，零回归风险。
     */
    private fun ampGetPreferExtend(pathWithExtend: String, fallbackPath: String): String {
        val r = ampRequest(pathWithExtend, "GET")
        if (r.code == 200) return r.text
        if (r.code == 400 && pathWithExtend != fallbackPath) {
            Logx.w(TAG, "端点暂不支持 extend=inFavorites，回落标准路径：$fallbackPath")
            return ampGet(fallbackPath)
        }
        throw RuntimeException("HTTP ${r.code} @ $pathWithExtend body=${r.text.take(200)}")
    }

    // ─────────────────────────── 账号 ───────────────────────────

    /** 账号信息（校验订阅并解析真实的 2 字母 storefront，缺失时回落 `/v1/me/storefront`）。 */
    fun getAccountInfo(): String {
        var resolvedSf = ""
        val txt = try {
            ampGet("/v1/me/account?meta=subscription")
        } catch (e: Throwable) {
            Logx.w(TAG, "/v1/me/account 请求失败，尝试 /v1/me/storefront: ${e.message}")
            ""
        }
        if (txt.isNotEmpty()) {
            try {
                val sub = JSONObject(txt).optJSONObject("meta")?.optJSONObject("subscription")
                resolvedSf = sub?.optString("storefront", "").orEmpty().trim().lowercase(Locale.ROOT)
            } catch (e: Throwable) {
                Logx.w(TAG, "解析 account 失败：${e.message}")
            }
        }
        if (!resolvedSf.matches(Regex("[a-z]{2}"))) {
            try {
                val sfRaw = ampGet("/v1/me/storefront")
                val id = JSONObject(sfRaw).optJSONArray("data")?.optJSONObject(0)
                    ?.optString("id", "").orEmpty().trim().lowercase(Locale.ROOT)
                if (id.matches(Regex("[a-z]{2}"))) resolvedSf = id
            } catch (e: Throwable) {
                Logx.w(TAG, "/v1/me/storefront 回落失败: ${e.message}")
            }
        }
        if (resolvedSf.matches(Regex("[a-z]{2}"))) {
            storefront = resolvedSf
            prefs.putString("storefront", resolvedSf)
            Logx.i(TAG, "账号区服已确认: $resolvedSf")
        }
        return txt
    }

    // ─────────────────────────── 资料库 ───────────────────────────

    /** 资料库歌曲（分页，顺带请求 `inFavorites` 被动收割喜爱状态）。 */
    fun getLibrarySongs(limit: Int, offset: Int): PageResult<AppleSong> {
        val base = "/v1/me/library/songs?limit=$limit&offset=$offset"
        val lang = langTag()
        val raw = ampGetPreferExtend(
            pathWithExtend = "$base&extend=artistUrl,inFavorites&include=albums,artists&l=$lang",
            fallbackPath = "$base&extend=artistUrl&include=albums,artists&l=$lang"
        )
        return parseSongs(raw, true)
    }

    /**
     * 轻量级资料库变化指纹（参考 Cider 增量同步）：
     * 仅拉取按添加时间倒序的前 50 首歌 ID + meta.total，用于判断资料库有无新增/删除，
     * 未变化时跳过耗时的 200 页全量同步。
     */
    fun getLibrarySongsFingerprint(): String {
        val path = "/v1/me/library/songs?limit=50&offset=0&sort=-dateAdded&l=${langTag()}"
        val root = JSONObject(ampGet(path))
        val total = root.optJSONObject("meta")?.optInt("total", -1) ?: -1
        val data = root.optJSONArray("data") ?: JSONArray()
        val ids = ArrayList<String>(data.length())
        for (i in 0 until data.length()) {
            val id = data.optJSONObject(i)?.optString("id", "").orEmpty()
            if (id.isNotEmpty()) ids.add(id)
        }
        return "$total:${ids.joinToString(",")}"
    }

    /** 资料库专辑（附带 catalog 关联与按添加时间倒序）。 */
    fun getLibraryAlbums(limit: Int, offset: Int): PageResult<AppleAlbum> {
        val path = "/v1/me/library/albums?limit=$limit&offset=$offset" +
            "&include=catalog&sort=-dateAdded&l=${langTag()}"
        return parseAlbums(ampGet(path), true)
    }

    /** 资料库歌单。 */
    fun getLibraryPlaylists(limit: Int, offset: Int): PageResult<ApplePlaylist> {
        return parsePlaylists(ampGet("/v1/me/library/playlists?limit=$limit&offset=$offset&l=${langTag()}"))
    }

    fun getAllLibraryPlaylists(): List<ApplePlaylist> {
        val playlists = ArrayList<ApplePlaylist>()
        var offset = 0
        var guard = 0
        while (guard < 50) {
            val page = getLibraryPlaylists(100, offset)
            playlists.addAll(page.items)
            offset += page.items.size
            if (page.next.isBlank() || page.items.size < 100) break
            guard++
        }
        return playlists
    }

    /** 歌单内的歌曲（自动歌单会 404，属正常；顺带请求 `inFavorites` 被动收割喜爱态）。 */
    fun getPlaylistTracks(playlistId: String, limit: Int, offset: Int): PageResult<AppleSong> {
        val base = "/v1/me/library/playlists/$playlistId/tracks?limit=$limit&offset=$offset&l=${langTag()}"
        val raw = ampGetPreferExtend("$base&extend=inFavorites", base)
        return parseSongs(raw, true)
    }

    fun favoritePlaylistId(): String = prefs.getString("favorite_playlist_id", "")

    fun setFavoritePlaylistId(playlistId: String) {
        require(playlistId.matches(Regex("[A-Za-z0-9._-]+"))) { "无效的歌单 ID" }
        prefs.putString("favorite_playlist_id", playlistId)
    }

    /**
     * 读取当前账号的喜爱目录歌曲 ID 集合：
     * 1) 优先直调官方 `/v1/me/favorites?types=songs`（不猜歌单名，覆盖未入库曲目）；
     * 2) 仅当直读失败或为空时，才降级到 Favorite Songs 智能歌单名称匹配兜底；
     * 3) 若两路均发生网络异常则抛出异常，避免覆盖本地已持久化缓存。
     */
    fun getFavoriteCatalogSongIds(): Set<String> {
        val direct = getDirectFavoriteSongIds()
        if (!direct.isNullOrEmpty()) {
            return direct
        }

        val favoritePlaylistNames = setOf(
            "favorite songs",
            "favourite songs",
            "favorites",
            "favourites",
            "liked songs",
            "喜爱歌曲",
            "喜爱的歌曲",
            "喜欢的歌曲",
            "喜欢的音乐",
            "喜爱的音乐",
            "最爱歌曲",
            "最爱音乐",
            "最喜欢的歌曲",
            "最喜欢的音乐",
            "favori parçalar",
            "favori şarkılar",
            "お気に入りの曲",
            "즐겨찾는 노래",
            "lieblingstitel",
            "morceaux favoris",
            "canciones favoritas",
            "brani preferiti",
            "músicas favoritas"
        ).mapTo(HashSet(), ::normalizeFavoritePlaylistName)

        fun findFavoritePlaylist(): ApplePlaylist? {
            val discovered = getAllLibraryPlaylists()
            return discovered.firstOrNull { playlist ->
                normalizeFavoritePlaylistName(playlist.name) in favoritePlaylistNames
            }
        }

        val configuredPlaylistId = favoritePlaylistId()
        var targetPlaylistId = configuredPlaylistId.takeIf(String::isNotBlank)
        if (targetPlaylistId == null) {
            val found = runCatching { findFavoritePlaylist() }.getOrNull()
            if (found != null) {
                targetPlaylistId = found.id
                setFavoritePlaylistId(found.id)
                Logx.i(TAG, "已自动绑定 Favorite Songs 兜底歌单：${found.id}")
            }
        }

        if (targetPlaylistId != null) {
            try {
                return getFavoritePlaylistCatalogSongIds(targetPlaylistId)
            } catch (configuredError: Exception) {
                Logx.w(TAG, "已绑定喜爱歌单不可读取，尝试重新发现：${configuredError.message}")
                val discoveredPlaylist = runCatching { findFavoritePlaylist() }
                    .getOrNull()?.takeIf { it.id != configuredPlaylistId }
                if (discoveredPlaylist != null) {
                    setFavoritePlaylistId(discoveredPlaylist.id)
                    try {
                        return getFavoritePlaylistCatalogSongIds(discoveredPlaylist.id)
                    } catch (_: Exception) {
                    }
                }
            }
        }

        if (direct != null) {
            return direct
        }
        throw IllegalStateException("获取喜爱歌曲列表失败")
    }

    /**
     * 分页读取 `/v1/me/favorites?types=songs`（完整分页 + media-user-token + platform=web）。
     * 返回 `null` 表示接口不可用或网络失败；返回非空集合（含空集）表示服务端明确响应 200。
     */
    private fun getDirectFavoriteSongIds(): Set<String>? {
        return try {
            val ids = LinkedHashSet<String>()
            var nextPath: String? = "/v1/me/favorites?types=songs&limit=100&l=${langTag()}&platform=web"
            var guard = 0
            var succeededAny = false
            while (!nextPath.isNullOrBlank() && guard < 30) {
                val r = ampRequest(nextPath, "GET", mapOf("media-user-token" to userToken))
                if (r.code != 200) {
                    if (!succeededAny) return null
                    break
                }
                succeededAny = true
                val json = JSONObject(r.text)
                val data = json.optJSONArray("data") ?: break
                for (i in 0 until data.length()) {
                    val item = data.optJSONObject(i) ?: continue
                    val id = item.optString("id")
                    if (id.isNotBlank()) ids.add(id)
                }
                val next = json.optString("next", "")
                nextPath = if (next.isNotBlank()) {
                    if (next.contains("platform=")) next else "$next&platform=web"
                } else {
                    null
                }
                guard++
            }
            if (succeededAny) ids else null
        } catch (e: Exception) {
            Logx.w(TAG, "getDirectFavoriteSongIds 读取失败: ${e.message}")
            null
        }
    }

    /**
     * 批量/单曲精准核验目录歌曲的收藏状态（参考 Cider `q38` + `r38`）：
     * 1) 优先批量查 `GET /v1/catalog/{sf}/songs?ids=...&extend=inFavorites`（每次最多 50 首）；
     * 2) 同时兼容 `attributes.inFavorites` 与旧版 `attributes.personalRating == 1`；
     * 3) 若当前区服缺失部分 ID 且非美区，用 `us` 补查缺失项；
     * 4) 若单曲查询仍未返回扩展字段，兜底查 `GET /v1/me/ratings/songs/{id}`（value==1 为喜欢，404 为未评分）。
     */
    fun getCatalogSongFavoriteStates(catalogSongIds: Collection<String>): Map<String, Boolean> {
        val cleanIds = catalogSongIds
            .map { it.removePrefix("apple:").trim() }
            .filter { it.isNotBlank() && !it.startsWith("i.") && it.matches(Regex("[A-Za-z0-9._-]+")) }
            .distinct()
        if (cleanIds.isEmpty() || !isAuthorized()) return emptyMap()

        val result = LinkedHashMap<String, Boolean>()
        val sf = effectiveStorefront()

        fun queryBatch(ids: List<String>, targetSf: String) {
            for (chunk in ids.chunked(50)) {
                try {
                    val path = "/v1/catalog/$targetSf/songs?ids=${chunk.joinToString(",")}" +
                        "&extend=inFavorites&l=${langTag(targetSf)}"
                    val r = ampRequest(path, "GET")
                    if (r.code != 200) continue
                    val data = JSONObject(r.text).optJSONArray("data") ?: continue
                    for (i in 0 until data.length()) {
                        val item = data.optJSONObject(i) ?: continue
                        val id = item.optString("id", "").trim()
                        if (id.isBlank()) continue
                        val attrs = item.optJSONObject("attributes") ?: continue
                        val fav = extractInFavorites(attrs)
                        if (fav != null) {
                            result[id] = fav
                        }
                    }
                } catch (e: Exception) {
                    Logx.w(TAG, "getCatalogSongFavoriteStates($targetSf) 失败：${e.message}")
                }
            }
        }

        queryBatch(cleanIds, sf)

        val missingAfterPrimary = cleanIds.filter { it !in result }
        if (missingAfterPrimary.isNotEmpty() && sf != "us") {
            queryBatch(missingAfterPrimary, "us")
        }

        // 单曲精准核验若 extend 未返回（极少数跨区/老账号场景），回落标准 Ratings 接口
        if (cleanIds.size == 1 && cleanIds.first() !in result) {
            val singleId = cleanIds.first()
            try {
                val enc = URLEncoder.encode(singleId, "UTF-8")
                val r = ampRequest("/v1/me/ratings/songs/$enc", "GET")
                when (r.code) {
                    200 -> {
                        val value = JSONObject(r.text)
                            .optJSONArray("data")
                            ?.optJSONObject(0)
                            ?.optJSONObject("attributes")
                            ?.optInt("value", 0)
                            ?: 0
                        result[singleId] = (value == 1)
                    }
                    404 -> result[singleId] = false
                }
            } catch (e: Exception) {
                Logx.w(TAG, "ratings 兜底查询失败 ($singleId)：${e.message}")
            }
        }

        if (result.isNotEmpty()) {
            notifySongFavoritesMap(result)
        }
        return result
    }

    private fun getFavoritePlaylistCatalogSongIds(playlistId: String): Set<String> {
        val songIds = LinkedHashSet<String>()
        val seenPageSignatures = HashSet<String>()
        var offset = 0
        var songPage = getPlaylistTracks(playlistId, 100, offset)
        var guard = 0
        while (songPage.items.isNotEmpty() && guard < 100) {
            val pageIds = songPage.items.map { song ->
                song.catalogId.ifBlank { song.id.takeUnless { it.startsWith("i.") }.orEmpty() }
            }.filter(String::isNotBlank)
            if (!seenPageSignatures.add(pageIds.joinToString(","))) break
            pageIds.forEach { songIds.add(it) }
            offset += songPage.items.size
            if (songPage.next.isBlank() || songPage.items.size < 100) break
            songPage = try {
                getPlaylistTracks(playlistId, 100, offset)
            } catch (e: Throwable) {
                if (e.message?.contains("404") == true) break
                throw e
            }
            guard++
        }
        return songIds
    }

    private fun normalizeFavoritePlaylistName(name: String): String =
        name.lowercase(java.util.Locale.ROOT)
            .replace(Regex("[^\\p{L}\\p{N}]"), "")

    /**
     * **目录歌单**的曲目。
     *
     * 主页/新发现里的「专属推荐歌单」「热门歌单」全是**目录歌单**（id 形如 `pl.xxx`），
     * 用 [getPlaylistTracks] 那条 `/v1/me/library/playlists/...` 路径取**永远是空的**
     * （资料库歌单才走那条）。必须用 `/v1/catalog/{sf}/playlists/...`。
     */
    fun getCatalogPlaylistTracks(playlistId: String, limit: Int, offset: Int): PageResult<AppleSong> {
        val sf = if (storefront.isNotEmpty()) storefront else "us"
        val base = "/v1/catalog/$sf/playlists/$playlistId/tracks?limit=$limit&offset=$offset&l=${langTag()}"
        val raw = ampGetPreferExtend("$base&extend=inFavorites", base)
        return parseSongs(raw, false).also { page ->
            localizeCatalogSongs(page.items)
        }
    }

    /**
     * 按 id 前缀自动选路径取歌单曲目。
     *
     *  - `p.xxx`  → 资料库歌单 → `/v1/me/library/playlists/...`
     *  - `pl.xxx` → 目录歌单   → `/v1/catalog/{sf}/playlists/...`
     *
     * 注意判断顺序：`pl.` 也以 `p` 开头，所以必须用 `startsWith("p.")` 来区分。
     */
    fun getAnyPlaylistTracks(
        playlistId: String,
        limit: Int,
        offset: Int,
        isLibraryPlaylist: Boolean = playlistId.startsWith("p.")
    ): PageResult<AppleSong> {
        return if (isLibraryPlaylist) {
            getPlaylistTracks(playlistId, limit, offset).also { page ->
                runCatching { localizeCatalogSongs(page.items, "cn") }
            }
        } else {
            getCatalogPlaylistTracks(playlistId, limit, offset)
        }
    }

    /** 从主页推荐资源读取歌单曲目，保留资料库歌单与目录歌单的真实资源类型。 */
    fun getRecommendedPlaylistTracks(
        playlistId: String,
        relatedCatalogId: String,
        isLibraryPlaylist: Boolean,
        limit: Int,
        offset: Int
    ): PageResult<AppleSong> {
        return when {
            !isLibraryPlaylist ->
                getCatalogPlaylistTracks(playlistId, limit, offset)
            relatedCatalogId.isNotBlank() ->
                getCatalogPlaylistTracks(relatedCatalogId, limit, offset)
            else ->
                getPlaylistTracks(playlistId, limit, offset)
        }
    }

    /** Read a recommended album's tracks from its catalog resource or library relationship. */
    fun getRecommendedAlbumTracks(
        albumId: String,
        relatedCatalogId: String,
        isLibraryAlbum: Boolean,
        resolvedCatalogId: String = "",
        catalogStorefront: String = storefront
    ): List<AppleSong> {
        val catalogId = resolvedCatalogId.ifBlank { relatedCatalogId }
        if (catalogId.isNotBlank()) {
            return getCatalogAlbumTracks(catalogId, catalogStorefront)
        }
        if (!isLibraryAlbum) return getCatalogAlbumTracks(albumId, catalogStorefront)
        require(albumId.matches(Regex("[A-Za-z0-9._-]+"))) { "无效的资料库专辑 ID" }
        val root = JSONObject(
            ampGet("/v1/me/library/albums/$albumId/tracks?limit=100&l=${langTag()}")
        )
        val tracks = root.optJSONArray("data")
            ?: throw IllegalStateException("Apple Music 没有返回资料库专辑曲目")
        return pickSongs(JSONObject().put("data", tracks), "data", true)
    }

    /** Load complete collection metadata, including the responsive portrait motion-art assets. */
    fun getRecommendedCollectionMetadata(
        item: ShelfItem,
        preferSquareArtwork: Boolean = false
    ): CollectionMetadata {
        require(item.isAlbum || item.isPlaylist) { "不支持获取此类型的详情：${item.type}" }

        val resourceType = if (item.isAlbum) "albums" else "playlists"
        val libraryType = if (item.isAlbum) "albums" else "playlists"
        var libraryAttributes = JSONObject()
        var catalogId = item.relatedCatalogId

        if (item.type.contains("library", ignoreCase = true) && catalogId.isBlank()) {
            require(item.id.matches(Regex("[A-Za-z0-9._-]+"))) { "无效的资料库内容 ID" }
            val libraryResource = JSONObject(
                ampGet(
                    "/v1/me/library/$libraryType/${item.id}" +
                        "?include=catalog&l=${langTag()}"
                )
            ).optJSONArray("data")?.optJSONObject(0)
                ?: throw IllegalStateException("Apple Music 没有返回《${item.title}》的详情")
            libraryAttributes = libraryResource.optJSONObject("attributes") ?: JSONObject()
            catalogId = libraryResource.optJSONObject("relationships")
                ?.optJSONObject("catalog")
                ?.optJSONArray("data")
                ?.optJSONObject(0)
                ?.optString("id", "")
                .orEmpty()
        }

        val catalogStorefront = item.catalogStorefront.ifBlank { storefront }
        val catalogLanguage = if (catalogStorefront == "cn") "zh-Hans-CN" else langTag()
        val catalogResource: JSONObject? =
            if (catalogId.isNotBlank() || !item.type.contains("library", true)) {
            val resolvedCatalogId = catalogId.ifBlank { item.id }
            require(resolvedCatalogId.matches(Regex("[A-Za-z0-9._-]+"))) {
                "无效的目录内容 ID"
            }
            catalogId = resolvedCatalogId
            val includeCurator = if (item.isPlaylist) "&include=curator" else "&include=artists"
            JSONObject(
                ampGet(
                    "/v1/catalog/$catalogStorefront/$resourceType/$resolvedCatalogId" +
                        "?extend=editorialArtwork%2CeditorialVideo$includeCurator" +
                        "&l=$catalogLanguage"
                )
            ).optJSONArray("data")?.optJSONObject(0)
                ?: throw IllegalStateException("Apple Music 没有返回《${item.title}》的目录详情")
        } else {
            null
        }
        val catalogAttributes = catalogResource?.optJSONObject("attributes") ?: JSONObject()

        val artwork = catalogAttributes.optJSONObject("editorialArtwork")
            ?.optJSONObject("staticDetailTall")
        val editorialVideo = catalogAttributes.optJSONObject("editorialVideo")
        val motion = if (preferSquareArtwork) {
            editorialVideo?.optJSONObject("motionDetailSquare")
                ?: editorialVideo?.optJSONObject("motionDetailTall")
                ?: editorialVideo?.optJSONObject("motionTallVideo3x4")
        } else {
            editorialVideo?.optJSONObject("motionDetailTall")
                ?: editorialVideo?.optJSONObject("motionTallVideo3x4")
                ?: editorialVideo?.optJSONObject("motionDetailSquare")
        }
        val preview = motion?.optJSONObject("previewFrame")
        val description = collectionDescription(catalogAttributes)
            .ifBlank { collectionDescription(libraryAttributes) }
            .ifBlank { item.collectionDescription }
        val creator = catalogAttributes.optString("curatorName", "")
            .ifBlank {
                catalogAttributes.optJSONObject("editorialNotes")
                    ?.optString("name", "")
                    .orEmpty()
            }
            .ifBlank { catalogAttributes.optString("artistName", "") }
            .ifBlank { libraryAttributes.optString("curatorName", "") }
            .ifBlank { item.creator }
        val creatorId = catalogResource?.optJSONObject("relationships")
            ?.optJSONObject("artists")
            ?.optJSONArray("data")
            ?.optJSONObject(0)
            ?.optString("id", "")
            .orEmpty()
        val ratioSource = preview ?: artwork
        val width = ratioSource?.optDouble("width", 0.0) ?: 0.0
        val height = ratioSource?.optDouble("height", 0.0) ?: 0.0
        val aspectRatio = if (width > 0.0 && height > 0.0) {
            (width / height).toFloat().coerceIn(0.5f, 2f)
        } else {
            item.artworkAspectRatio
        }

        return CollectionMetadata(
            title = catalogAttributes.optString("name", "").ifBlank { item.title },
            catalogId = catalogId,
            creator = creator,
            creatorId = creatorId,
            description = description,
            trackCount = catalogAttributes.optInt("trackCount", 0)
                .takeIf { it > 0 }
                ?: libraryAttributes.optInt("trackCount", 0)
                .takeIf { it > 0 }
                ?: item.trackCount,
            updatedAt = catalogAttributes.optString("lastModifiedDate", "")
                .ifBlank { catalogAttributes.optString("releaseDate", "") }
                .ifBlank { libraryAttributes.optString("lastModifiedDate", "") }
                .ifBlank { item.updatedAt },
            artworkUrl = motionArtworkUrl(
                preview,
                targetWidth = 600,
                targetHeight = if (preferSquareArtwork) 600 else 800
            )
                .ifBlank { artwork?.optString("url", "").orEmpty() }
                .ifBlank {
                    catalogAttributes.optJSONObject("artwork")?.optString("url", "").orEmpty()
                }
                .ifBlank { item.artwork },
            ambientVideoUrl = motion?.optString("video", "").orEmpty()
                .ifBlank { item.ambientVideoUrl },
            ambientPreviewUrl = if (preferSquareArtwork) {
                item.ambientPreviewUrl
            } else {
                motionArtworkUrl(preview, 600, 800)
            }
                .ifBlank { item.ambientPreviewUrl },
            ambientSquareVideoUrl = editorialVideo
                ?.optJSONObject("motionDetailSquare")
                ?.optString("video", "")
                .orEmpty()
                .ifBlank { item.ambientSquareVideoUrl },
            ambientSquarePreviewUrl = motionArtworkUrl(
                editorialVideo?.optJSONObject("motionDetailSquare")?.optJSONObject("previewFrame"),
                600,
                600
            ).ifBlank { item.ambientSquarePreviewUrl },
            artworkAspectRatio = aspectRatio
        )
    }

    private fun motionArtworkUrl(
        frame: JSONObject?,
        targetWidth: Int,
        targetHeight: Int
    ): String {
        val url = frame?.optString("url", "").orEmpty()
        if (url.isBlank()) return ""
        return url.replace("{w}", targetWidth.toString())
            .replace("{h}", targetHeight.toString())
            .replace("{f}", "jpg")
    }

    private fun collectionDescription(attributes: JSONObject): String {
        val description = attributes.opt("description")
        return when (description) {
            is JSONObject -> description.optString(
                "standard",
                description.optString("stringForDisplay", "")
            )
            is String -> description
            else -> attributes.optJSONObject("editorialNotes")
                ?.optString("standard", "")
                .orEmpty()
        }
    }

    fun langTag(sf: String = storefront): String = when (sf.trim().lowercase(Locale.ROOT)) {
        "cn", "zh" -> "zh-Hans-CN"
        "jp" -> "ja-JP"
        "kr" -> "ko-KR"
        "tw", "hk" -> "zh-Hant-TW"
        "tr" -> "tr-TR"
        else -> "en-US"
    }

    private fun encodeQuery(value: String): String =
        URLEncoder.encode(value.trim(), "UTF-8").replace("+", "%20")

    // ─────────────────────────── 目录 / 搜索 ───────────────────────────

    private fun searchOnce(term: String, limit: Int, lang: String, sf: String = effectiveStorefront()): AppleSearchResult {
        val effectiveSf = sf.ifBlank { effectiveStorefront() }
        val safeLimit = limit.coerceIn(1, 25)
        val enc = encodeQuery(term)
        val base = "/v1/catalog/$effectiveSf/search?term=$enc" +
            "&types=songs,albums,artists,playlists,stations&with=topResults&limit=$safeLimit&l=$lang"
        val root = JSONObject(ampGetPreferExtend("$base&extend=inFavorites", base))
        val results = root.optJSONObject("results") ?: JSONObject()
        val out = AppleSearchResult()
        out.songs = pickSongs(results.optJSONObject("songs") ?: JSONObject(), "data", false)
        out.albums = pickAlbums(results.optJSONObject("albums") ?: JSONObject(), "data", false).onEach {
            it.catalogStorefront = effectiveSf
        }
        out.artists = pickArtists(results.optJSONObject("artists") ?: JSONObject(), "data")
        out.playlists = pickPlaylists(results.optJSONObject("playlists") ?: JSONObject(), "data").onEach {
            it.isLibrary = false
        }
        out.stations = pickStations(results.optJSONObject("stations") ?: JSONObject(), "data")
        out.topResults = parseTopResults(results.optJSONObject("topResults"), effectiveSf)
        return out
    }

    /**
     * Apple Music 官方搜索联想词与直达热门结果（参考 Cider `zz.x0`）：
     * `GET /v1/catalog/{sf}/search/suggestions?kinds=terms,topResults`
     * 手表端输入 2~3 字即可一键点选联想词或直达歌手/专辑/歌曲，大幅减少小屏打字。
     */
    fun getSearchSuggestions(term: String, limit: Int = 5): List<AppleSearchSuggestion> {
        val clean = term.trim()
        if (clean.isEmpty()) return emptyList()
        val sf = effectiveStorefront()
        val lang = when {
            ArtistAliasTable.hasJapaneseKana(clean) -> "ja-JP"
            hasHanCharacters(clean) -> "zh-Hans-CN"
            else -> langTag(sf)
        }
        val safeLimit = limit.coerceIn(1, 10)
        return try {
            val enc = encodeQuery(clean)
            val path = "/v1/catalog/$sf/search/suggestions?term=$enc" +
                "&kinds=terms,topResults" +
                "&types=artists,albums,songs,playlists,stations" +
                "&limit%5Bresults%3Aterms%5D=$safeLimit" +
                "&limit%5Bresults%3AtopResults%5D=3" +
                "&l=$lang"
            val root = JSONObject(ampGet(path))
            val suggestions = root.optJSONObject("results")?.optJSONArray("suggestions") ?: return emptyList()
            val out = ArrayList<AppleSearchSuggestion>(suggestions.length())
            val seenTerms = HashSet<String>()
            for (i in 0 until suggestions.length()) {
                val obj = suggestions.optJSONObject(i) ?: continue
                val kind = obj.optString("kind", "").trim()
                if (kind.equals("terms", ignoreCase = true)) {
                    val searchTerm = obj.optString("searchTerm", "").trim()
                    val displayTerm = ChineseText.toSimplified(
                        obj.optString("displayTerm", searchTerm).trim()
                    )
                    if (searchTerm.isNotBlank() && seenTerms.add(searchTerm.lowercase(Locale.ROOT))) {
                        out.add(
                            AppleSearchSuggestion(
                                kind = "terms",
                                searchTerm = searchTerm,
                                displayTerm = displayTerm.ifBlank { searchTerm }
                            )
                        )
                    }
                } else if (kind.equals("topResults", ignoreCase = true)) {
                    val content = obj.optJSONObject("content") ?: continue
                    val top = parseTopResultObject(content, sf) ?: continue
                    out.add(
                        AppleSearchSuggestion(
                            kind = "topResults",
                            topResult = top
                        )
                    )
                }
            }
            out
        } catch (e: Throwable) {
            Logx.w(TAG, "getSearchSuggestions failed ($clean): ${e.message}")
            emptyList()
        }
    }

    /**
     * 查询 Apple Music 自身的 topResults 首位实体：
     * 当用户输入西方艺人的中文译名/常用名（Apple 目录 attributes.name 仅存英文名，如「阿黛尔」→ Adele）时，
     * Apple 搜索引擎会把该艺人直接排为 topResults[0]（type == "artists"），而搜歌名时 topResults[0] 为 songs。
     */
    private fun searchTopResultArtist(term: String, lang: String, sf: String): AppleArtist? {
        val clean = term.trim()
        if (clean.isEmpty()) return null
        return try {
            val enc = encodeQuery(clean)
            val path = "/v1/catalog/$sf/search?term=$enc" +
                "&types=songs,albums,artists&with=topResults&limit=5&l=$lang"
            val root = JSONObject(ampGet(path))
            val topData = root.optJSONObject("results")
                ?.optJSONObject("topResults")
                ?.optJSONArray("data")
                ?: return null
            if (topData.length() == 0) return null
            val first = topData.optJSONObject(0) ?: return null
            if (!first.optString("type", "").equals("artists", ignoreCase = true)) {
                return null
            }
            val parsed = pickArtists(JSONObject().put("data", JSONArray().put(first)), "data")
            parsed.firstOrNull { isCatalogArtistId(it.id) && it.name.isNotBlank() }
        } catch (e: Throwable) {
            Logx.w(TAG, "searchTopResultArtist failed $clean ($sf/$lang): ${e.message}")
            null
        }
    }

    /**
     * 轻量级在线双语艺人名解析（仅当中文查询在 Apple 多区服均无中文原名且无 topResults 艺人时触发）：
     * 通过公开音乐检索提取实时的「英文原名 (中文名)」对应关系（不依赖任何静态字典），
     * 后续仍必须回到 Apple Music 目录进行严格精确匹配校验。
     */
    private fun resolveLatinArtistNamesViaQQ(chineseQuery: String): List<String> {
        val clean = chineseQuery.trim()
        val queryKey = ArtistAliasTable.normalizeKey(clean)
        if (queryKey.length < 2 || !ArtistAliasTable.hasHanCharacters(clean)) return emptyList()
        return try {
            val enc = URLEncoder.encode(clean, "UTF-8")
            val url = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?format=json&p=1&n=5&w=$enc&t=0"
            val resp = Http.request(
                url = url,
                method = "GET",
                headers = mapOf(
                    "Referer" to "https://y.qq.com/",
                    "User-Agent" to UA
                ),
                connectTimeoutMs = 3000,
                readTimeoutMs = 4000
            )
            if (resp.code !in 200..299 || resp.text.isBlank()) return emptyList()
            val root = JSONObject(resp.text)
            if (root.optInt("code", -1) != 0) return emptyList()
            val data = root.optJSONObject("data") ?: return emptyList()

            val out = LinkedHashSet<String>()

            fun extractLatinFromBilingual(raw: String, requireExactHanMatch: Boolean) {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) return
                val variants = ArtistAliasTable.extractCandidateNameVariants(trimmed)
                val latinVariants = variants.filter {
                    ArtistAliasTable.hasLatinLetters(it) &&
                        !ArtistAliasTable.hasHanCharacters(it) &&
                        !ArtistAliasTable.hasJapaneseKana(it)
                }
                if (latinVariants.isEmpty()) return
                if (!requireExactHanMatch) {
                    out.addAll(latinVariants)
                    return
                }
                val hanMatched = variants.any {
                    ArtistAliasTable.hasHanCharacters(it) &&
                        ArtistAliasTable.normalizeKey(it) == queryKey
                }
                if (hanMatched) {
                    out.addAll(latinVariants)
                }
            }

            // 1) 直达歌手卡片（type == 2）：在线精确识别中文译名与常用外号（如「阿黛尔」「霉霉」「火星哥」）
            val zhida = data.optJSONObject("zhida")
            if (zhida != null && zhida.optInt("type", 0) == 2) {
                val singer = zhida.optJSONObject("zhida_singer")
                if (singer != null) {
                    extractLatinFromBilingual(singer.optString("singerName", ""), requireExactHanMatch = false)
                    extractLatinFromBilingual(singer.optString("other_name", ""), requireExactHanMatch = false)
                }
            }

            // 2) 曲目歌手字段：严格要求括号内/外的中文名与查询词归一化完全相等，避免把歌名误判成歌手
            if (out.isEmpty()) {
                val songs = data.optJSONObject("song")?.optJSONArray("list")
                if (songs != null) {
                    for (i in 0 until minOf(5, songs.length())) {
                        val singers = songs.optJSONObject(i)?.optJSONArray("singer") ?: continue
                        for (j in 0 until singers.length()) {
                            val name = singers.optJSONObject(j)?.optString("name", "").orEmpty()
                            extractLatinFromBilingual(name, requireExactHanMatch = true)
                        }
                    }
                }
            }

            out.take(2)
        } catch (e: Throwable) {
            Logx.w(TAG, "resolveLatinArtistNamesViaQQ failed $clean: ${e.message}")
            emptyList()
        }
    }

    /**
     * 搜索（歌曲/专辑/艺人）：按账号区服语言优先检索，含中文词时跨区批量 ISRC 精准映射置顶（保持国区相关度顺序）。
     */
    fun search(term: String, limit: Int): AppleSearchResult {
        val query = term.trim()
        if (query.isEmpty()) return AppleSearchResult()

        val sf = effectiveStorefront()
        val lang = langTag(sf)
        val queryHasHan = hasHanCharacters(query)
        val queryHasKana = ArtistAliasTable.hasJapaneseKana(query)
        val queryHasLatin = ArtistAliasTable.hasLatinLetters(query) && !queryHasHan && !queryHasKana

        val merged = AppleSearchResult()
        val seenArtist = HashSet<String>()
        val seenAlbum = HashSet<String>()
        val seenAlbumSig = HashSet<String>()
        val seenSong = HashSet<String>()
        val seenPlaylist = HashSet<String>()
        val seenStation = HashSet<String>()
        val seenTopKey = HashSet<String>()

        fun addAlbumIfUnique(album: AppleAlbum) {
            if (album.id.isNotBlank() && !seenAlbum.add(album.id)) return
            val sig = "${ArtistAliasTable.normalizeKey(album.name)}|${ArtistAliasTable.normalizeKey(album.artistName)}"
            if (sig.length > 1 && !seenAlbumSig.add(sig)) return
            merged.albums.add(album)
        }

        fun topResultKey(top: AppleTopResult): String {
            val id = top.artist?.id ?: top.album?.id ?: top.song?.id ?: top.playlist?.id ?: top.station?.id ?: ""
            return "${top.kind}:$id"
        }

        fun ingestExtras(part: AppleSearchResult) {
            for (p in part.playlists) {
                if (p.id.isNotBlank() && seenPlaylist.add(p.id)) merged.playlists.add(p)
            }
            for (st in part.stations) {
                if (st.id.isNotBlank() && seenStation.add(st.id)) merged.stations.add(st)
            }
            for (top in part.topResults) {
                val k = topResultKey(top)
                if (k.length > 2 && seenTopKey.add(k)) merged.topResults.add(top)
            }
        }

        val langs = LinkedHashSet<String>().apply {
            add(lang)
            if (queryHasKana) add("ja-JP")
            if (queryHasHan || sf == "cn") add("zh-Hans-CN")
            add("en-US")
        }

        var succeeded = 0
        var firstError: Throwable? = null
        val scriptMatchesPrimary = when {
            queryHasKana -> lang == "ja-JP"
            queryHasHan -> lang.startsWith("zh")
            queryHasLatin -> lang == "en-US"
            else -> true
        }
        for ((i, lg) in langs.withIndex()) {
            try {
                val part = searchOnce(query, limit, lg, sf)
                succeeded++
                for (a in part.artists) if (a.id.isNotBlank() && seenArtist.add(a.id)) merged.artists.add(a)
                for (a in part.albums) addAlbumIfUnique(a)
                for (a in part.songs) if (seenSong.add(a.id)) merged.songs.add(a)
                ingestExtras(part)
                if (i == 0 && scriptMatchesPrimary && merged.songs.size >= 10 && merged.artists.isNotEmpty()) break
            } catch (e: Throwable) {
                if (firstError == null) firstError = e
                Logx.w(TAG, "search with lang=$lg failed: ${e.message}")
            }
        }

        // 跨国区批量 ISRC 智能匹配：单次 filter[isrc] 批量查询，同时合并国区艺人/专辑候选
        if (sf != "cn" && queryHasHan) {
            try {
                val cnPart = searchOnce(query, limit = 15, lang = "zh-Hans-CN", sf = "cn")
                succeeded++
                for (cnArtist in cnPart.artists) {
                    if (cnArtist.id.isNotBlank() && seenArtist.add(cnArtist.id)) {
                        merged.artists.add(cnArtist)
                    }
                }
                for (cnAlbum in cnPart.albums) {
                    addAlbumIfUnique(cnAlbum)
                }
                for (cnPlaylist in cnPart.playlists) {
                    if (cnPlaylist.id.isNotBlank() && seenPlaylist.add(cnPlaylist.id)) {
                        merged.playlists.add(cnPlaylist)
                    }
                }
                val isrcs = cnPart.songs.mapNotNull { it.isrc.takeIf(String::isNotBlank) }.distinct()
                if (isrcs.isNotEmpty()) {
                    val byIsrc = getCatalogSongsByIsrcs(isrcs, sf)
                    val orderedPromotions = ArrayList<AppleSong>()
                    val promotedIds = HashSet<String>()
                    for (cnSong in cnPart.songs) {
                        val key = cnSong.isrc.uppercase(Locale.ROOT)
                        val matched = byIsrc[key] ?: continue
                        if (!promotedIds.add(matched.id)) continue
                        matched.name = ChineseText.toSimplified(cnSong.name)
                        matched.artistName = ChineseText.toSimplified(cnSong.artistName)
                        matched.albumName = ChineseText.toSimplified(cnSong.albumName)
                        if (!seenSong.add(matched.id)) {
                            // 已存在较低位置：移除旧项后按国区顺位置顶并保留中文化名称
                            merged.songs.removeAll { it.id == matched.id }
                        }
                        orderedPromotions.add(matched)
                    }
                    if (orderedPromotions.isNotEmpty()) {
                        merged.songs.addAll(0, orderedPromotions)
                    }
                }
            } catch (e: Throwable) {
                if (firstError == null) firstError = e
                Logx.w(TAG, "cross-storefront ISRC search failed: ${e.message}")
            }
        }

        // 若运行时动态缓存已记录该艺人的另一语种名称，补充一次检索补全曲目/专辑
        val cachedAlt = ArtistAliasTable.lookup(query)
        if (cachedAlt.isNotEmpty() && !cachedAlt.equals(query, ignoreCase = true) && merged.songs.size < 5) {
            val altLang = when {
                ArtistAliasTable.hasHanCharacters(cachedAlt) -> "zh-Hans-CN"
                ArtistAliasTable.hasJapaneseKana(cachedAlt) -> "ja-JP"
                else -> "en-US"
            }
            try {
                val mapped = searchOnce(cachedAlt, limit, altLang, sf)
                succeeded++
                for (a in mapped.artists) if (a.id.isNotBlank() && seenArtist.add(a.id)) merged.artists.add(a)
                for (a in mapped.albums) addAlbumIfUnique(a)
                ingestExtras(mapped)
                val fs = mapped.songs.filter { seenSong.add(it.id) }
                merged.songs.addAll(0, fs)
            } catch (e: Throwable) {
                if (firstError == null) firstError = e
                Logx.w(TAG, "dynamic alias search failed $cachedAlt: ${e.message}")
            }
        }

        if (succeeded == 0 && firstError != null) {
            throw RuntimeException("搜索失败：${firstError.message}", firstError)
        }

        localizeCatalogSongs(merged.songs, "cn", resolveMissingByIsrc = false)
        return merged
    }

    /**
     * Apple Music 原生歌词搜索：
     * 通过 `amp-api.music.apple.com` 的 `with=lyricHighlights,lyrics,naturalLanguage,serverBubbles`
     * 直接检索曲库歌词索引，并提取 `meta.snippets` 中的 `kind == "lyric"` 高亮片段；
     * 非国区账号搜索中文歌词时额外补充国区检索并通过 ISRC 映射回当前账号区服，确保结果可直接播放。
     */
    fun searchSongsByLyrics(term: String, limit: Int = 15): List<AppleLyricSearchHit> {
        val query = term.trim()
        if (query.isEmpty()) return emptyList()

        val sf = effectiveStorefront()
        val safeLimit = limit.coerceIn(1, 25)
        val queryHasHan = hasHanCharacters(query)
        val queryHasKana = ArtistAliasTable.hasJapaneseKana(query)
        val primaryLang = when {
            queryHasKana -> "ja-JP"
            queryHasHan -> "zh-Hans-CN"
            else -> langTag(sf)
        }

        val hits = ArrayList<AppleLyricSearchHit>()
        val seenIds = HashSet<String>()
        var succeeded = 0
        var firstError: Throwable? = null

        fun ingest(batch: List<AppleLyricSearchHit>) {
            for (item in batch) {
                val id = item.song.id.trim()
                if (id.isEmpty() || !seenIds.add(id)) continue
                hits.add(item)
            }
        }

        try {
            ingest(searchLyricsOnce(query, safeLimit, primaryLang, sf))
            succeeded++
        } catch (e: Throwable) {
            firstError = e
            Logx.w(TAG, "searchSongsByLyrics primary failed ($sf/$primaryLang): ${e.message}")
        }

        if (sf != "cn" && queryHasHan) {
            try {
                val cnHits = searchLyricsOnce(
                    term = query,
                    limit = minOf(safeLimit, 15),
                    lang = "zh-Hans-CN",
                    sf = "cn"
                )
                succeeded++
                val isrcs = cnHits.mapNotNull { it.song.isrc.takeIf(String::isNotBlank) }.distinct()
                if (isrcs.isNotEmpty()) {
                    val byIsrc = getCatalogSongsByIsrcs(isrcs, sf)
                    val mapped = ArrayList<AppleLyricSearchHit>()
                    for (cnHit in cnHits) {
                        val key = cnHit.song.isrc.uppercase(Locale.ROOT)
                        val matched = byIsrc[key] ?: continue
                        matched.name = ChineseText.toSimplified(cnHit.song.name)
                        matched.artistName = ChineseText.toSimplified(cnHit.song.artistName)
                        matched.albumName = ChineseText.toSimplified(cnHit.song.albumName)
                        mapped.add(
                            AppleLyricSearchHit(
                                song = matched,
                                lyricSnippet = cnHit.lyricSnippet,
                                hasLyricSnippet = cnHit.hasLyricSnippet
                            )
                        )
                    }
                    for (m in mapped.reversed()) {
                        val existingIdx = hits.indexOfFirst { it.song.id == m.song.id }
                        if (existingIdx >= 0) {
                            if (m.hasLyricSnippet && !hits[existingIdx].hasLyricSnippet) {
                                hits[existingIdx] = m
                            }
                        } else {
                            seenIds.add(m.song.id)
                            hits.add(0, m)
                        }
                    }
                }
            } catch (e: Throwable) {
                if (firstError == null) firstError = e
                Logx.w(TAG, "searchSongsByLyrics cross-storefront cn failed: ${e.message}")
            }
        }

        if (succeeded == 0 && firstError != null) {
            throw RuntimeException("Apple Music 歌词搜索失败：${firstError.message}", firstError)
        }

        val songsToLocalize = hits.mapTo(ArrayList(hits.size)) { it.song }
        if (songsToLocalize.isNotEmpty()) {
            localizeCatalogSongs(songsToLocalize, "cn", resolveMissingByIsrc = false)
        }

        return hits.withIndex()
            .sortedWith(
                compareBy<IndexedValue<AppleLyricSearchHit>>(
                    { if (it.value.hasLyricSnippet) 0 else 1 },
                    { it.index }
                )
            )
            .map { it.value }
            .take(safeLimit)
    }

    private fun searchLyricsOnce(
        term: String,
        limit: Int,
        lang: String,
        sf: String
    ): List<AppleLyricSearchHit> {
        val effectiveSf = sf.ifBlank { effectiveStorefront() }
        val safeLimit = limit.coerceIn(1, 25)
        val enc = encodeQuery(term)
        val path = "/v1/catalog/$effectiveSf/search?term=$enc" +
            "&types=songs&limit=$safeLimit&l=$lang" +
            "&format%5Bresources%5D=map&omit%5Bresource%5D=autos" +
            "&with=lyricHighlights,lyrics,naturalLanguage,serverBubbles"
        val root = JSONObject(ampGet(path))
        val results = root.optJSONObject("results") ?: JSONObject()
        val songResources = root.optJSONObject("resources")?.optJSONObject("songs")

        val out = ArrayList<AppleLyricSearchHit>()
        val seenIds = HashSet<String>()

        fun extractSnippet(vararg objs: JSONObject?): String {
            for (obj in objs) {
                val snippets = obj?.optJSONObject("meta")?.optJSONArray("snippets") ?: continue
                for (i in 0 until snippets.length()) {
                    val item = snippets.optJSONObject(i) ?: continue
                    if (!item.optString("kind", "").equals("lyric", ignoreCase = true)) continue
                    val text = item.optString("text", "")
                        .replace(Regex("<[^>]*>"), "")
                        .replace("&amp;", "&")
                        .replace("&quot;", "\"")
                        .replace("&#39;", "'")
                        .replace(Regex("\\s+"), " ")
                        .trim()
                    if (text.isNotBlank()) return ChineseText.toSimplified(text)
                }
            }
            return ""
        }

        fun collectGroup(group: JSONObject?, filterSongsOnly: Boolean) {
            val data = group?.optJSONArray("data") ?: return
            for (i in 0 until data.length()) {
                val ref = data.optJSONObject(i) ?: continue
                val type = ref.optString("type", "")
                if (filterSongsOnly && !type.equals("songs", ignoreCase = true)) continue
                val id = ref.optString("id", "").trim()
                if (id.isEmpty() || !seenIds.add(id)) continue

                val hydrated = if (ref.optJSONObject("attributes") != null) {
                    ref
                } else {
                    songResources?.optJSONObject(id) ?: continue
                }
                val parsed = pickSongs(JSONObject().put("data", JSONArray().put(hydrated)), "data", false)
                    .firstOrNull() ?: continue
                val snippet = extractSnippet(ref, hydrated)
                out.add(
                    AppleLyricSearchHit(
                        song = parsed,
                        lyricSnippet = snippet,
                        hasLyricSnippet = snippet.isNotBlank()
                    )
                )
            }
        }

        collectGroup(results.optJSONObject("top"), filterSongsOnly = true)
        collectGroup(results.optJSONObject("topResults"), filterSongsOnly = true)
        collectGroup(results.optJSONObject("song"), filterSongsOnly = false)
        collectGroup(results.optJSONObject("songs"), filterSongsOnly = false)
        return out
    }

    /** 批量按目录艺人 ID 拉取指定语言下的艺人名称、曲风与官方头像。 */
    fun getCatalogArtistsByIds(
        artistIds: List<String>,
        lang: String = langTag(),
        targetStorefront: String = effectiveStorefront()
    ): Map<String, AppleArtist> {
        val cleanIds = artistIds.map { it.trim() }
            .filter { isCatalogArtistId(it) }
            .distinct()
        if (cleanIds.isEmpty()) return emptyMap()
        val sf = targetStorefront.ifBlank { effectiveStorefront() }
        val out = LinkedHashMap<String, AppleArtist>()
        for (chunk in cleanIds.chunked(25)) {
            try {
                val raw = ampGet("/v1/catalog/$sf/artists?ids=${chunk.joinToString(",")}&l=$lang")
                val parsed = pickArtists(JSONObject(raw), "data")
                for (artist in parsed) {
                    if (isCatalogArtistId(artist.id)) {
                        out[artist.id] = artist
                    }
                }
            } catch (e: Throwable) {
                Logx.w(TAG, "getCatalogArtistsByIds failed ($sf/$lang): ${e.message}")
            }
        }
        return out
    }

    /** 按语种动态跨区检索艺人（不依赖静态字典，利用 Apple Music 全球统一艺人 ID）。 */
    fun searchArtistsOnly(term: String, limit: Int): List<AppleArtist> {
        val query = term.trim()
        if (query.isEmpty()) return emptyList()
        val safeLimit = limit.coerceIn(1, 25)
        val sf = effectiveStorefront()
        val primaryLang = langTag(sf)
        val queryHasHan = ArtistAliasTable.hasHanCharacters(query)
        val queryHasKana = ArtistAliasTable.hasJapaneseKana(query)
        val queryHasLatin = ArtistAliasTable.hasLatinLetters(query) && !queryHasHan && !queryHasKana

        val out = ArrayList<AppleArtist>()
        val seen = HashSet<String>()

        fun hasDirectExactMatch(): Boolean =
            out.any { ArtistAliasTable.matchesArtistName(it.name, query) }

        fun queryOnce(q: String, lang: String, targetSf: String = sf) {
            try {
                val enc = encodeQuery(q)
                val path = "/v1/catalog/$targetSf/search?term=$enc&types=artists&limit=$safeLimit&l=$lang"
                val root = JSONObject(ampGet(path))
                val results = root.optJSONObject("results") ?: JSONObject()
                for (artist in pickArtists(results.optJSONObject("artists") ?: JSONObject(), "data")) {
                    if (isCatalogArtistId(artist.id) && seen.add(artist.id)) out.add(artist)
                }
            } catch (e: Throwable) {
                Logx.w(TAG, "searchArtistsOnly failed $q ($targetSf/$lang): ${e.message}")
            }
        }

        queryOnce(query, primaryLang, sf)

        if (queryHasKana && !hasDirectExactMatch()) {
            if (primaryLang != "ja-JP") queryOnce(query, "ja-JP", sf)
            if (sf != "jp" && !hasDirectExactMatch()) queryOnce(query, "ja-JP", "jp")
        }

        if (queryHasHan && !queryHasKana && !hasDirectExactMatch()) {
            if (sf != "cn") queryOnce(query, "zh-Hans-CN", "cn")
            if (sf != "tw" && !hasDirectExactMatch()) queryOnce(query, "zh-Hant-TW", "tw")
        }

        if (queryHasLatin && !hasDirectExactMatch()) {
            if (primaryLang != "en-US") queryOnce(query, "en-US", sf)
            if (sf != "us" && !hasDirectExactMatch()) queryOnce(query, "en-US", "us")
        }

        return out
    }

    /**
     * 精准匹配歌手（完全动态跨区服/多语言解析，不依赖静态字典）：
     * - Pass 1：规范化直接匹配当前候选（简繁、日语新字体、拉丁重音、括号双语名）；
     * - Pass 2：按查询词文字系统动态跨区发现（CN/TW 查中文、US 查英文、JP 查日语），
     *           并利用 Apple Music 全球统一艺人 ID 批量查询目标区服多语言官方名称进行精准核验；
     * - Pass 3：若查询中文名而 Apple 目录仅存英文名（如西方艺人译名/外号），
     *           依次通过 Apple 实时 topResults（跨语种实体保护）及实时双语歌手检索解析英文原名再回 Apple 精准匹配；
     * - Pass 4：用当前账号真实区服补全最终展示名称、曲风与官方头像，并写入运行时动态缓存。
     */
    fun resolveExactArtists(
        term: String,
        initialCandidates: List<AppleArtist> = emptyList(),
        maxResults: Int = 3
    ): List<AppleArtist> {
        val query = term.trim()
        val queryKey = ArtistAliasTable.normalizeKey(query)
        if (queryKey.isEmpty()) return emptyList()

        val sf = effectiveStorefront()
        val primaryLang = langTag(sf)
        val queryHasHan = ArtistAliasTable.hasHanCharacters(query)
        val queryHasKana = ArtistAliasTable.hasJapaneseKana(query)
        val queryHasLatin = ArtistAliasTable.hasLatinLetters(query) && !queryHasHan && !queryHasKana

        val orderedCandidates = ArrayList<AppleArtist>()
        val candidateById = LinkedHashMap<String, AppleArtist>()

        fun ingestCandidates(list: List<AppleArtist>) {
            for (artist in list) {
                if (artist.name.isBlank()) continue
                if (isCatalogArtistId(artist.id)) {
                    val existing = candidateById[artist.id]
                    if (existing == null) {
                        val copy = artist.copy()
                        candidateById[artist.id] = copy
                        orderedCandidates.add(copy)
                    } else {
                        if (existing.artworkUrl.isBlank() && artist.artworkUrl.isNotBlank()) {
                            existing.artworkUrl = artist.artworkUrl
                        }
                        if (existing.genreNames.isEmpty() && artist.genreNames.isNotEmpty()) {
                            existing.genreNames = artist.genreNames
                        }
                    }
                } else if (artist.id.isBlank()) {
                    orderedCandidates.add(artist.copy())
                }
            }
        }

        ingestCandidates(initialCandidates)

        val matchedByKey = LinkedHashMap<String, AppleArtist>()

        fun collectDirectMatches(pool: List<AppleArtist>) {
            val targetKeys = ArtistAliasTable.exactTargetKeys(query)
            for (artist in pool) {
                val dedupKey = artist.id.ifBlank { "name:${ArtistAliasTable.normalizeKey(artist.name)}" }
                if (dedupKey in matchedByKey) continue
                if (ArtistAliasTable.matchesTargetKeys(artist.name, targetKeys)) {
                    matchedByKey[dedupKey] = artist
                }
            }
        }

        // Pass 1：直接匹配初始候选
        collectDirectMatches(orderedCandidates)

        // Pass 2a：未命中时，按语种动态跨区补充艺人候选（中文→cn/tw，英文→us，日语假名→jp）
        if (matchedByKey.isEmpty()) {
            ingestCandidates(searchArtistsOnly(query, 8))
            collectDirectMatches(orderedCandidates)
        }

        // Pass 2b：利用全球统一目录艺人 ID，批量拉取跨区服/多语言官方名进行动态精准核验
        if (matchedByKey.isEmpty() && orderedCandidates.isNotEmpty()) {
            val probeIds = orderedCandidates
                .asSequence()
                .filter { isCatalogArtistId(it.id) }
                .map { it.id }
                .distinct()
                .take(8)
                .toList()

            if (probeIds.isNotEmpty()) {
                val probeTargets = LinkedHashSet<Pair<String, String>>()
                when {
                    queryHasKana -> {
                        probeTargets.add("jp" to "ja-JP")
                        if (sf != "jp") probeTargets.add(sf to "ja-JP")
                    }
                    queryHasLatin -> {
                        probeTargets.add("us" to "en-US")
                        if (sf != "us") probeTargets.add(sf to "en-US")
                    }
                    queryHasHan -> {
                        probeTargets.add("cn" to "zh-Hans-CN")
                        probeTargets.add("tw" to "zh-Hant-TW")
                        probeTargets.add("jp" to "ja-JP")
                    }
                }
                val targetKeys = ArtistAliasTable.exactTargetKeys(query)
                for ((probeSf, probeLang) in probeTargets) {
                    if (matchedByKey.isNotEmpty()) break
                    val localizedMap = getCatalogArtistsByIds(probeIds, lang = probeLang, targetStorefront = probeSf)
                    for (id in probeIds) {
                        val localized = localizedMap[id] ?: continue
                        if (ArtistAliasTable.matchesTargetKeys(localized.name, targetKeys)) {
                            val base = candidateById[id] ?: localized
                            if (base.artworkUrl.isBlank() && localized.artworkUrl.isNotBlank()) {
                                base.artworkUrl = localized.artworkUrl
                            }
                            if (base.genreNames.isEmpty() && localized.genreNames.isNotEmpty()) {
                                base.genreNames = localized.genreNames
                            }
                            matchedByKey[id] = base
                            ArtistAliasTable.registerDynamicAliases(listOf(query, base.name, localized.name))
                        }
                    }
                }
            }
        }

        // Pass 3：中文搜索西方艺人（Apple 全球目录均无中文原名，仅存英文名）的动态实时解析
        if (matchedByKey.isEmpty() && queryHasHan && !queryHasKana && queryKey.length >= 2) {
            // 3a. 检查 Apple Music CN 实时 topResults（仅当首位直接为跨语种拉丁艺人时采用，防止歌名或中文前缀误判）
            val topArtist = searchTopResultArtist(query, lang = "zh-Hans-CN", sf = "cn")
            if (topArtist != null &&
                !ArtistAliasTable.hasHanCharacters(topArtist.name) &&
                !ArtistAliasTable.hasJapaneseKana(topArtist.name) &&
                ArtistAliasTable.hasLatinLetters(topArtist.name)
            ) {
                matchedByKey[topArtist.id] = topArtist
                ArtistAliasTable.registerDynamicAliases(listOf(query, topArtist.name))
            }

            // 3b. 若 Apple topResults 未直接命中（如中文外号或较新译名），实时查询双语英文原名再回 Apple 精确匹配
            if (matchedByKey.isEmpty()) {
                val latinNames = resolveLatinArtistNamesViaQQ(query)
                for (latinName in latinNames) {
                    if (matchedByKey.isNotEmpty()) break
                    val latinCandidates = searchArtistsOnly(latinName, 6)
                    for (cand in latinCandidates) {
                        if (ArtistAliasTable.matchesDirectName(cand.name, latinName)) {
                            matchedByKey[cand.id] = cand
                            ArtistAliasTable.registerDynamicAliases(listOf(query, latinName, cand.name))
                        }
                    }
                }
            }
        }

        if (matchedByKey.isEmpty()) return emptyList()

        // Pass 4：用当前账号真实区服统一本地化展示名、曲风与官方头像
        val matchedIds = matchedByKey.values
            .map { it.id }
            .filter { isCatalogArtistId(it) }
            .distinct()
        if (matchedIds.isNotEmpty()) {
            val localEnriched = getCatalogArtistsByIds(matchedIds, lang = primaryLang, targetStorefront = sf)
            for (artist in matchedByKey.values) {
                val fresh = localEnriched[artist.id] ?: continue
                if (fresh.name.isNotBlank()) {
                    if (artist.name.isNotBlank() &&
                        ArtistAliasTable.normalizeKey(artist.name) != ArtistAliasTable.normalizeKey(fresh.name)
                    ) {
                        ArtistAliasTable.registerDynamicAliases(listOf(query, artist.name, fresh.name))
                    }
                    artist.name = fresh.name
                }
                if (fresh.artworkUrl.isNotBlank()) {
                    artist.artworkUrl = fresh.artworkUrl
                }
                if (fresh.genreNames.isNotEmpty()) {
                    artist.genreNames = fresh.genreNames
                }
            }
            val stillMissingArt = matchedByKey.values
                .filter { isCatalogArtistId(it.id) && it.artworkUrl.isBlank() }
                .map { it.id }
            if (stillMissingArt.isNotEmpty()) {
                val fallbackSf = if (sf == "us") "cn" else "us"
                val fallbackMap = getCatalogArtistsByIds(
                    stillMissingArt,
                    lang = langTag(fallbackSf),
                    targetStorefront = fallbackSf
                )
                for (artist in matchedByKey.values) {
                    if (artist.artworkUrl.isBlank()) {
                        fallbackMap[artist.id]?.artworkUrl?.takeIf(String::isNotBlank)?.let {
                            artist.artworkUrl = it
                        }
                    }
                }
            }
        }

        for (artist in matchedByKey.values) {
            if (artist.name.isNotBlank() && ArtistAliasTable.normalizeKey(artist.name) != queryKey) {
                ArtistAliasTable.registerDynamicAliases(listOf(query, artist.name))
            }
        }

        return matchedByKey.values
            .sortedWith(
                compareByDescending<AppleArtist> { it.artworkUrl.isNotBlank() }
                    .thenByDescending { isCatalogArtistId(it.id) }
            )
            .take(maxResults)
    }

    /** 目录艺人详情（使用当前账号真实区服，避免非国区 404）。 */
    fun getCatalogArtist(artistId: String): AppleArtist? {
        if (!isCatalogArtistId(artistId)) return null
        val sf = effectiveStorefront()
        return try {
            fun fetchArtistResource(
                targetSf: String,
                language: String,
                includeMotionArtwork: Boolean = true
            ): JSONObject {
                val motionExtension = if (includeMotionArtwork) "%2CeditorialVideo" else ""
                return JSONObject(
                    ampGet(
                        "/v1/catalog/$targetSf/artists/$artistId" +
                            "?extend=artistBio%2CbornOrFormed%2Corigin%2CeditorialArtwork%2C" +
                            "hero%2ChasBiographyContent%2CisGroup%2CplainEditorialNotes" +
                            motionExtension +
                            "&include=artist-biography-canvas" +
                            "&format%5Bresources%5D=map&l=$language&platform=web"
                    )
                )
            }

            fun textContent(value: Any?): String = when (value) {
                is String -> value.trim()
                is JSONObject -> sequenceOf(
                    "standard",
                    "text",
                    "value",
                    "content",
                    "description",
                    "paragraphs",
                    "data"
                )
                    .map { key -> textContent(value.opt(key)) }
                    .firstOrNull(String::isNotBlank)
                    .orEmpty()
                is JSONArray -> (0 until value.length())
                    .asSequence()
                    .map { index -> textContent(value.opt(index)) }
                    .filter(String::isNotBlank)
                    .joinToString("\n\n")
                else -> ""
            }

            fun editorialDescription(attributes: JSONObject): String {
                return sequenceOf("artistBio", "plainEditorialNotes", "editorialNotes")
                    .map { key -> textContent(attributes.opt(key)) }
                    .firstOrNull(String::isNotBlank)
                    .orEmpty()
            }

            fun canvasBiography(response: JSONObject): String {
                val paragraphs = LinkedHashSet<String>()
                fun collect(value: Any?) {
                    when (value) {
                        is JSONObject -> {
                            val attributes = value.optJSONObject("attributes")
                            val style = attributes?.optJSONObject("display")
                                ?.optString("style", "")
                            if (style == "artist-about-text") {
                                textContent(attributes.opt("text"))
                                    .takeIf(String::isNotBlank)
                                    ?.let(paragraphs::add)
                            }
                            val keys = value.keys()
                            while (keys.hasNext()) collect(value.opt(keys.next()))
                        }
                        is JSONArray -> {
                            for (index in 0 until value.length()) collect(value.opt(index))
                        }
                    }
                }
                collect(response)
                return paragraphs.joinToString("\n\n")
            }

            val primaryLang = if (sf == "cn") "zh-Hans-CN" else langTag(sf)
            val fallbackStorefronts = LinkedHashSet<Pair<String, String>>().apply {
                add(sf to primaryLang)
                if (sf != "us") add("us" to "en-US")
                if (sf != "cn") add("cn" to "zh-Hans-CN")
            }
            var root: JSONObject? = null
            var lastErr: Throwable? = null
            for ((trySf, tryLang) in fallbackStorefronts) {
                try {
                    root = fetchArtistResource(trySf, tryLang)
                    break
                } catch (e: Throwable) {
                    lastErr = e
                }
            }
            val resolvedRoot = root ?: throw (lastErr ?: IllegalStateException("艺人信息拉取失败"))
            val data = resolvedRoot.optJSONArray("data") ?: return null
            if (data.length() == 0) return null
            val artistReference = data.optJSONObject(0) ?: return null
            val artistResource = resolveResource(
                artistReference,
                resolvedRoot.optJSONObject("resources") ?: JSONObject()
            )
            val a = AppleArtist()
            a.id = artistResource.optString("id", artistReference.optString("id", ""))
            val attrs = artistResource.optJSONObject("attributes") ?: JSONObject()
            a.name = ChineseText.toSimplified(attrs.optString("name", ""))
            a.artworkUrl = extractArtistArtwork(attrs)
            a.bornOrFormed = attrs.optString("bornOrFormed", "")
            a.isGroup = attrs.optBoolean("isGroup", false)
            a.genreNames = attrs.optJSONArray("genreNames")?.let { genres ->
                (0 until genres.length())
                    .map { index -> genres.optString(index, "").trim() }
                    .filter(String::isNotBlank)
            }.orEmpty()
            val editorialVideo = attrs.optJSONObject("editorialVideo")
            val motion = editorialVideo?.optJSONObject("motionArtistFullscreen16x9")
                ?: editorialVideo?.optJSONObject("motionArtistWide16x9")
                ?: editorialVideo?.optJSONObject("motionArtistSquare1x1")
            val preview = motion?.optJSONObject("previewFrame")
            a.motionVideoUrl = motion?.optString("video", "").orEmpty()
            a.motionPreviewUrl = preview?.optString("url", "").orEmpty()
                .replace("{w}", "2400")
                .replace("{h}", "1350")
                .replace("{f}", "jpg")
            a.motionBackgroundColor = preview?.optString("bgColor", "").orEmpty()
            a.motionTextColor = preview?.optString("textColor1", "").orEmpty()
            a.editorialDescription = canvasBiography(resolvedRoot).ifBlank { editorialDescription(attrs) }
            if (a.editorialDescription.isBlank() && primaryLang != "zh-Hans-CN") {
                try {
                    val zhRoot = fetchArtistResource(sf, "zh-Hans-CN", includeMotionArtwork = false)
                    val zhRef = zhRoot.optJSONArray("data")?.optJSONObject(0)
                    val zhArtist = zhRef?.let { resolveResource(it, zhRoot.optJSONObject("resources") ?: JSONObject()) }
                    val zhAttrs = zhArtist?.optJSONObject("attributes") ?: JSONObject()
                    a.editorialDescription = canvasBiography(zhRoot).ifBlank { editorialDescription(zhAttrs) }
                } catch (_: Exception) {
                }
            }
            if (a.editorialDescription.isBlank() && primaryLang != "en-US") {
                try {
                    val enRoot = fetchArtistResource(sf, "en-US", includeMotionArtwork = false)
                    val enRef = enRoot.optJSONArray("data")?.optJSONObject(0)
                    val enArtist = enRef?.let { resolveResource(it, enRoot.optJSONObject("resources") ?: JSONObject()) }
                    val enAttrs = enArtist?.optJSONObject("attributes") ?: JSONObject()
                    a.editorialDescription = editorialDescription(enAttrs).ifBlank { canvasBiography(enRoot) }
                } catch (_: Exception) {
                }
            }
            if (a.name.isEmpty()) null else a
        } catch (e: Throwable) {
            Logx.w(TAG, "getCatalogArtist failed $artistId: ${e.message}")
            null
        }
    }

    /** 某位目录艺人的专辑列表（使用当前账号真实区服，保证专辑曲目可播放）。 */
    fun getCatalogArtistAlbums(artistId: String, limit: Int, offset: Int): List<AppleAlbum> {
        val sf = effectiveStorefront()
        val path = "/v1/catalog/$sf/artists/$artistId/albums?limit=$limit&offset=$offset&l=${langTag(sf)}"
        return pickAlbums(JSONObject(ampGet(path)), "data", false).onEach {
            it.catalogStorefront = sf
        }
    }

    fun getCatalogArtistTopSongsPage(
        artistId: String,
        limit: Int = 20,
        offset: Int = 0
    ): PageResult<AppleSong> {
        require(isCatalogArtistId(artistId)) { "无效的目录艺人 ID" }
        val sf = effectiveStorefront()
        val base = "/v1/catalog/$sf/artists/$artistId/view/top-songs" +
            "?l=${langTag(sf)}&limit=$limit&offset=$offset"
        val raw = ampGetPreferExtend("$base&extend=inFavorites", base)
        return parseSongs(raw, false).also { page ->
            page.items.forEach { it.artistId = artistId }
        }
    }

    fun getCatalogArtistTopSongs(
        artistId: String,
        limit: Int = 20,
        offset: Int = 0
    ): List<AppleSong> = getCatalogArtistTopSongsPage(artistId, limit, offset).items

    fun getFavoriteCatalogArtistIds(): Set<String>? {
        return try {
            val ids = LinkedHashSet<String>()
            var nextPath: String? = "/v1/me/favorites?types=artists&limit=100&l=${langTag()}&platform=web"
            var guard = 0
            while (!nextPath.isNullOrBlank() && guard < 50) {
                val r = ampRequest(nextPath, "GET", mapOf("media-user-token" to userToken))
                if (r.code != 200) break
                val root = JSONObject(r.text)
                val data = root.optJSONArray("data") ?: break
                for (index in 0 until data.length()) {
                    data.optJSONObject(index)?.optString("id")
                        ?.takeIf(String::isNotBlank)
                        ?.let(ids::add)
                }
                val next = root.optString("next", "")
                nextPath = if (next.isNotBlank()) {
                    if (next.contains("platform=")) next else "$next&platform=web"
                } else {
                    null
                }
                guard++
            }
            ids
        } catch (error: Exception) {
            Logx.w(TAG, "无法读取已收藏艺人（此视图可能不受 storefront 支持）：${error.message}")
            null
        }
    }

    fun setCatalogArtistFavorite(artistId: String, favorite: Boolean) {
        require(artistId.matches(Regex("[A-Za-z0-9._-]+"))) { "无效的目录艺人 ID" }
        val encodedId = URLEncoder.encode(artistId, "UTF-8")
        val path = "/v1/me/favorites?art%5Burl%5D=f&ids%5Bartists%5D=$encodedId" +
            "&l=${langTag()}&platform=web"
        val response = ampRequest(
            path = path,
            method = if (favorite) "POST" else "DELETE",
            extraHeaders = mapOf("media-user-token" to userToken)
        )
        if (response.code !in 200..299) {
            throw IllegalStateException(
                "${if (favorite) "收藏" else "取消收藏"}艺人失败，HTTP " +
                    "${response.code}：${response.text.take(300)}"
            )
        }
        Logx.i(TAG, "catalog artist ${if (favorite) "favorited" else "unfavorited"} (${response.code}): $artistId")
    }

    /**
     * 单请求聚合拉取歌手完整主页（参考 Cider `zz.java` 单请求 `views=` 聚合策略）：
     * 1 次 HTTP 请求同时获取艺人信息、收藏态 (`inFavorites`)、简介、最新发布、热门歌曲、
     * 精选专辑、单曲/EP、现场专辑、合辑、艺人精选歌单与相似艺人，大幅降低手表网络延迟与电量开销。
     */
    fun getCatalogArtistPage(artistId: String, initialTopSongsLimit: Int = 5): AppleArtistPage {
        require(isCatalogArtistId(artistId)) { "无效的目录艺人 ID" }
        val sf = effectiveStorefront()
        val lang = langTag(sf)
        val safeTopLimit = initialTopSongsLimit.coerceIn(1, 25)
        val viewsParam = "latest-release,top-songs,full-albums,singles,live-albums,compilation-albums,playlists,similar-artists"
        val extendParam = "artistBio,bornOrFormed,isGroup,origin,inFavorites"

        fun fetchSingleShot(targetSf: String, targetLang: String): JSONObject {
            val path = "/v1/catalog/$targetSf/artists/$artistId" +
                "?views=$viewsParam" +
                "&extend=$extendParam" +
                "&limit%5Bartists%3Atop-songs%5D=$safeTopLimit" +
                "&l=$targetLang"
            return JSONObject(ampGet(path))
        }

        var usedSf = sf
        val root: JSONObject = try {
            fetchSingleShot(sf, lang)
        } catch (primaryErr: Throwable) {
            if (sf != "us") {
                Logx.w(TAG, "单请求拉取艺人 $artistId ($sf) 失败，尝试美区兜底：${primaryErr.message}")
                usedSf = "us"
                fetchSingleShot("us", "en-US")
            } else {
                throw primaryErr
            }
        }

        val dataArr = root.optJSONArray("data")
        val artistObj = dataArr?.optJSONObject(0)
            ?: throw IllegalStateException("Apple Music 没有找到此艺人")
        val resources = root.optJSONObject("resources")
        val attrs = artistObj.optJSONObject("attributes") ?: JSONObject()

        val artist = AppleArtist(
            id = artistObj.optString("id", artistId).ifBlank { artistId },
            name = ChineseText.toSimplified(attrs.optString("name", "")),
            artworkUrl = extractArtistArtwork(attrs),
            bornOrFormed = attrs.optString("bornOrFormed", ""),
            isGroup = attrs.optBoolean("isGroup", false),
            genreNames = attrs.optJSONArray("genreNames")?.let { genres ->
                (0 until genres.length())
                    .map { idx -> genres.optString(idx, "").trim() }
                    .filter(String::isNotBlank)
            }.orEmpty(),
            editorialDescription = attrs.optString("artistBio", "").trim()
                .ifBlank {
                    val notes = attrs.optJSONObject("editorialNotes")
                    notes?.optString("standard", "")?.trim()
                        ?.ifBlank { notes.optString("short", "").trim() }
                        .orEmpty()
                },
            inFavorites = attrs.optBoolean("inFavorites", false)
        )

        val views = artistObj.optJSONObject("views") ?: JSONObject()

        fun hydrateViewWrapper(viewName: String): JSONObject {
            val viewObj = views.optJSONObject(viewName) ?: return JSONObject()
            val rawData = viewObj.optJSONArray("data") ?: return viewObj
            if (resources == null) return viewObj
            val hydrated = JSONArray()
            for (i in 0 until rawData.length()) {
                val entry = rawData.optJSONObject(i) ?: continue
                if (entry.optJSONObject("attributes") != null) {
                    hydrated.put(entry)
                } else {
                    val type = entry.optString("type", "")
                    val id = entry.optString("id", "")
                    val resolved = resources.optJSONObject(type)?.optJSONObject(id)
                    hydrated.put(resolved ?: entry)
                }
            }
            return JSONObject().put("data", hydrated)
        }

        val topSongs = pickSongs(hydrateViewWrapper("top-songs"), "data", false)
            .take(safeTopLimit)
            .onEach { it.artistId = artist.id }
            .toMutableList()

        var albums = pickAlbums(hydrateViewWrapper("full-albums"), "data", false)
            .onEach {
                it.catalogStorefront = usedSf
                it.artistId = artist.id
            }
        val singles = pickAlbums(hydrateViewWrapper("singles"), "data", false)
            .onEach {
                it.catalogStorefront = usedSf
                it.artistId = artist.id
            }
        val liveAlbums = pickAlbums(hydrateViewWrapper("live-albums"), "data", false)
            .onEach {
                it.catalogStorefront = usedSf
                it.artistId = artist.id
            }
        val compilationAlbums = pickAlbums(hydrateViewWrapper("compilation-albums"), "data", false)
            .onEach {
                it.catalogStorefront = usedSf
                it.artistId = artist.id
            }

        // 若少数冷门艺人未返回 full-albums 且无 singles，仅此时补一次常规 albums 兜底
        if (albums.isEmpty() && singles.isEmpty()) {
            albums = runCatching {
                getCatalogArtistAlbums(artist.id, limit = 20, offset = 0)
                    .filterNot { it.isSingle }
                    .onEach { it.artistId = artist.id }
                    .toMutableList()
            }.getOrDefault(ArrayList())
        }

        val latestRelease = pickAlbums(hydrateViewWrapper("latest-release"), "data", false)
            .firstOrNull()
            ?.also {
                it.catalogStorefront = usedSf
                it.artistId = artist.id
            }
            ?: (albums + singles).maxByOrNull { it.releaseDate }?.also { it.artistId = artist.id }

        val playlists = pickPlaylists(hydrateViewWrapper("playlists"), "data")
            .onEach { it.isLibrary = false }
        val similarArtists = pickArtists(hydrateViewWrapper("similar-artists"), "data")

        if (topSongs.isNotEmpty() && usedSf != "cn") {
            runCatching { localizeCatalogSongs(topSongs, "cn", resolveMissingByIsrc = false) }
        }

        return AppleArtistPage(
            artist = artist,
            topSongs = topSongs,
            latestRelease = latestRelease,
            albums = albums,
            singles = singles,
            liveAlbums = liveAlbums,
            compilationAlbums = compilationAlbums,
            musicVideos = emptyList(),
            playlists = playlists,
            similarArtists = similarArtists
        )
    }

    /** 目录歌曲所属的专辑 id。 */
    fun getCatalogSongAlbumId(songId: String, catalogStorefront: String = effectiveStorefront()): String {
        if (songId.isEmpty()) return ""
        val sf = catalogStorefront.ifBlank { effectiveStorefront() }
        return try {
            val language = langTag(sf)
            val data = JSONObject(
                ampGet(
                    "/v1/catalog/$sf/songs/$songId" +
                        "?include=albums&l=$language"
                )
            )
                .optJSONArray("data") ?: return ""
            if (data.length() == 0) return ""
            data.getJSONObject(0).optJSONObject("relationships")
                ?.optJSONObject("albums")?.optJSONArray("data")?.optJSONObject(0)?.optString("id", "") ?: ""
        } catch (e: Throwable) {
            Logx.w(TAG, "getCatalogSongAlbumId failed $songId: ${e.message}")
            ""
        }
    }

    /** Fetch the catalog album represented by a song's albums relationship. */
    fun getCatalogAlbumForSong(
        songId: String,
        catalogStorefront: String = effectiveStorefront()
    ): AppleAlbum? {
        val albumId = getCatalogSongAlbumId(songId, catalogStorefront)
        if (albumId.isBlank()) return null
        return getCatalogAlbum(albumId, catalogStorefront)
    }

    fun getCatalogAlbum(albumId: String, catalogStorefront: String = effectiveStorefront()): AppleAlbum? {
        if (albumId.isBlank()) return null
        val sf = catalogStorefront.ifBlank { effectiveStorefront() }
        val language = langTag(sf)
        val data = JSONObject(
            ampGet("/v1/catalog/$sf/albums/$albumId?include=artists&l=$language")
        ).optJSONArray("data") ?: return null
        return pickAlbums(JSONObject().put("data", data), "data", false).firstOrNull()
            ?.also { it.catalogStorefront = sf }
    }

    /**
     * 一次请求拉取目录专辑的完整元数据、主艺人 ID 与曲目列表：
     * - 优先在当前账号真实区服拉取，保证每首曲目可直接播放；
     * - 若当前区服 404 且来源区服不同（如跨区中文专辑搜索），自动回落来源区服并通过 ISRC 映射曲目 ID 至当前区服。
     * 注意：Apple 的 `albums/{id}?include=tracks` **不允许带 limit**。
     */
    fun getCatalogAlbumDetail(
        albumId: String,
        catalogStorefront: String = effectiveStorefront()
    ): AppleAlbumDetail {
        val cleanId = albumId.trim()
        require(cleanId.isNotBlank() && cleanId.matches(Regex("[A-Za-z0-9._-]+"))) { "无效的专辑 ID" }
        val userSf = effectiveStorefront()
        val tryStorefronts = LinkedHashSet<String>().apply {
            add(userSf)
            val preferred = catalogStorefront.trim().lowercase(Locale.ROOT)
            if (preferred.matches(Regex("[a-z]{2}"))) add(preferred)
            if (userSf != "cn") add("cn")
            if (userSf != "us") add("us")
        }

        var loadedObj: JSONObject? = null
        var loadedSf = userSf
        var lastError: Throwable? = null
        for (trySf in tryStorefronts) {
            try {
                val lang = langTag(trySf)
                val base = "/v1/catalog/$trySf/albums/$cleanId?include=tracks,artists&l=$lang"
                val data = JSONObject(
                    ampGetPreferExtend("$base&extend=inFavorites", base)
                ).optJSONArray("data")
                if (data != null && data.length() > 0) {
                    loadedObj = data.optJSONObject(0)
                    loadedSf = trySf
                    break
                }
            } catch (e: Throwable) {
                lastError = e
                Logx.w(TAG, "getCatalogAlbumDetail failed $cleanId ($trySf): ${e.message}")
            }
        }
        val albumObj = loadedObj
            ?: throw IllegalStateException(lastError?.message ?: "Apple Music 没有找到该专辑")

        val album = pickAlbums(JSONObject().put("data", JSONArray().put(albumObj)), "data", false)
            .firstOrNull()
            ?: throw IllegalStateException("解析专辑数据失败")
        album.catalogStorefront = loadedSf

        val tracksNode = albumObj.optJSONObject("relationships")?.optJSONObject("tracks")
        val rawTracks = if (tracksNode != null) {
            pickSongs(tracksNode, "data", false)
        } else {
            ArrayList()
        }

        // 若专辑来自非当前账号区服，通过批量 ISRC 将曲目 ID 映射到当前账号区服以确保可播放
        val tracks = if (loadedSf != userSf && rawTracks.isNotEmpty()) {
            val isrcs = rawTracks.mapNotNull { it.isrc.takeIf(String::isNotBlank) }.distinct()
            val byIsrc = if (isrcs.isNotEmpty()) getCatalogSongsByIsrcs(isrcs, userSf) else emptyMap()
            rawTracks.mapTo(ArrayList(rawTracks.size)) { track ->
                val mapped = track.isrc.takeIf(String::isNotBlank)?.let {
                    byIsrc[it.uppercase(Locale.ROOT)]
                }
                if (mapped != null) {
                    mapped.apply {
                        if (track.name.isNotBlank() && hasHanCharacters(track.name)) name = track.name
                        if (track.artistName.isNotBlank() && hasHanCharacters(track.artistName)) artistName = track.artistName
                        if (track.albumName.isNotBlank() && hasHanCharacters(track.albumName)) albumName = track.albumName
                        if (trackNumber <= 0) trackNumber = track.trackNumber
                        if (discNumber <= 0) discNumber = track.discNumber
                    }
                } else {
                    track
                }
            }
        } else {
            rawTracks
        }

        for (t in tracks) {
            if (t.albumId.isBlank()) t.albumId = album.id
            if (t.albumName.isBlank()) t.albumName = album.name
            if (t.artworkUrl.isBlank()) t.artworkUrl = album.artworkUrl
            if (!isCatalogArtistId(t.artistId) && isCatalogArtistId(album.artistId)) {
                t.artistId = album.artistId
            }
        }
        if (!isCatalogArtistId(album.artistId)) {
            album.artistId = tracks.firstOrNull { isCatalogArtistId(it.artistId) }?.artistId.orEmpty()
        }
        if (album.trackCount <= 0 && tracks.isNotEmpty()) {
            album.trackCount = tracks.size
        }

        runCatching { localizeCatalogSongs(tracks, if (userSf == "cn") "cn" else loadedSf) }
        return AppleAlbumDetail(album = album, tracks = tracks)
    }

    /**
     * 目录专辑的曲目。
     * 注意：Apple 的 `albums/{id}?include=tracks` **不允许带 limit**
     * （会返回 400 "Limit may not be supplied on this request"）。
     */
    fun getCatalogAlbumTracks(
        albumId: String,
        catalogStorefront: String = effectiveStorefront()
    ): List<AppleSong> {
        if (albumId.isEmpty()) return emptyList()
        return getCatalogAlbumDetail(albumId, catalogStorefront).tracks
    }

    fun localizeCatalogSongs(
        songs: MutableList<AppleSong>,
        catalogStorefront: String = "cn",
        resolveMissingByIsrc: Boolean = false
    ) {
        if (songs.isEmpty()) return
        val songsToLocalize = songs.filter {
            !hasHanCharacters(it.name) || !hasHanCharacters(it.artistName)
        }
        if (songsToLocalize.isEmpty()) return
        // 严格过滤掉 i.xxx 资料库 ID，避免整批 400；按每批最多 50 个分块请求
        val catalogIds = songsToLocalize.map { it.catalogId.ifBlank { it.id } }
            .filter { it.isNotBlank() && !it.startsWith("i.") }
            .distinct()
        val localized = HashMap<String, AppleSong>()
        val sf = catalogStorefront.ifBlank { "cn" }
        for (chunk in catalogIds.chunked(50)) {
            try {
                val data = JSONObject(
                    ampGet(
                        "/v1/catalog/$sf/songs?ids=${chunk.joinToString(",")}" +
                            "&include=artists&l=zh-Hans-CN"
                    )
                ).optJSONArray("data") ?: continue
                for (index in 0 until data.length()) {
                    val item = data.optJSONObject(index) ?: continue
                    val attributes = item.optJSONObject("attributes") ?: continue
                    val id = item.optString("id", "")
                    if (id.isBlank()) continue
                    localized[id] = AppleSong(
                        id = id,
                        name = ChineseText.toSimplified(attributes.optString("name", "")),
                        artistName = ChineseText.toSimplified(attributes.optString("artistName", "")),
                        albumName = ChineseText.toSimplified(attributes.optString("albumName", "")),
                        isrc = attributes.optString("isrc", ""),
                        artistId = item.optJSONObject("relationships")
                            ?.optJSONObject("artists")
                            ?.optJSONArray("data")
                            ?.optJSONObject(0)
                            ?.optString("id", "")
                            .orEmpty()
                    )
                }
            } catch (error: Exception) {
                Logx.w(TAG, "catalog song ID localization chunk failed: ${error.message}")
            }
        }
        songsToLocalize.forEach { song ->
            var localizedSong = localized[song.catalogId.ifBlank { song.id }]
            if (
                (localizedSong == null || !hasHanCharacters(localizedSong.name + localizedSong.artistName)) &&
                resolveMissingByIsrc &&
                song.isrc.isNotBlank()
            ) {
                localizedSong = try {
                    getChineseCatalogSongByIsrc(song.isrc)
                } catch (error: Exception) {
                    Logx.w(TAG, "catalog song ISRC localization failed for ${song.isrc}: ${error.message}")
                    null
                }
            }
            if (
                localizedSong == null ||
                !hasHanCharacters(localizedSong.name + localizedSong.artistName)
            ) return@forEach
            if (localizedSong.name.isNotBlank()) {
                song.name = ChineseText.toSimplified(localizedSong.name)
            }
            if (localizedSong.artistName.isNotBlank()) {
                song.artistName = ChineseText.toSimplified(localizedSong.artistName)
            }
            if (localizedSong.albumName.isNotBlank()) {
                song.albumName = ChineseText.toSimplified(localizedSong.albumName)
            }
            if (!isCatalogArtistId(song.artistId) && isCatalogArtistId(localizedSong.artistId)) {
                song.artistId = localizedSong.artistId
            }
        }
    }

    /** 批量按 ISRC 解析目标区服的目录歌曲（返回 UPPERCASE ISRC -> AppleSong）。 */
    fun getCatalogSongsByIsrcs(isrcs: List<String>, targetStorefront: String = storefront): Map<String, AppleSong> {
        val clean = isrcs.map { it.trim() }.filter(String::isNotBlank).distinct()
        if (clean.isEmpty()) return emptyMap()
        val sf = targetStorefront.ifBlank { effectiveStorefront() }
        val lang = langTag(sf)
        val out = LinkedHashMap<String, AppleSong>()
        for (chunk in clean.chunked(25)) {
            try {
                val encoded = URLEncoder.encode(chunk.joinToString(","), "UTF-8")
                val raw = ampGet("/v1/catalog/$sf/songs?filter%5Bisrc%5D=$encoded&l=$lang")
                val root = JSONObject(raw)
                val songs = pickSongs(root, "data", false)
                for (song in songs) {
                    val key = song.isrc.uppercase(Locale.ROOT)
                    if (key.isNotBlank() && !out.containsKey(key)) {
                        out[key] = song
                    }
                }
            } catch (e: Throwable) {
                Logx.w(TAG, "getCatalogSongsByIsrcs failed ($sf): ${e.message}")
            }
        }
        return out
    }

    fun getCatalogSongByIsrc(isrc: String, targetStorefront: String = storefront): AppleSong? {
        if (isrc.isBlank()) return null
        return getCatalogSongsByIsrcs(listOf(isrc), targetStorefront)[isrc.trim().uppercase(Locale.ROOT)]
    }

    private fun getChineseCatalogSongByIsrc(isrc: String): AppleSong? =
        getCatalogSongByIsrc(isrc, "cn")

    /** 云资料库歌曲 id（i.xxxx）→ 曲库 catalogId。 */
    fun librarySongCatalogId(libraryId: String): String {
        if (libraryId.isEmpty()) return ""
        return try {
            val root = JSONObject(
                ampGet("/v1/me/library/songs/$libraryId?include=catalog&l=en-US")
            )
            val data = root.optJSONArray("data") ?: return ""
            if (data.length() == 0) return ""
            val song = data.getJSONObject(0)
            val attributes = song.optJSONObject("attributes")
            val playParamsId = attributes?.optJSONObject("playParams")
                ?.optString("catalogId", "")
                .orEmpty()
            if (playParamsId.isNotBlank()) return playParamsId

            val relationships = song.optJSONObject("relationships")
            for (key in listOf("catalog", "catalog-songs")) {
                val related = relationships?.optJSONObject(key)?.optJSONArray("data")
                    ?.optJSONObject(0)
                    ?.optString("id", "")
                    .orEmpty()
                if (related.isNotBlank()) return related
            }
            ""
        } catch (e: Throwable) {
            Logx.w(TAG, "librarySongCatalogId failed $libraryId: ${e.message}")
            ""
        }
    }

    /** 云资料库艺人 id（r.xxxx）→ 曲库数字目录艺人 id。 */
    fun libraryArtistCatalogId(libraryArtistId: String): String {
        val clean = libraryArtistId.trim()
        if (clean.isEmpty() || !clean.startsWith("r.")) return ""
        return try {
            val root = JSONObject(
                ampGet("/v1/me/library/artists/$clean?include=catalog&l=en-US")
            )
            val data = root.optJSONArray("data") ?: return ""
            if (data.length() == 0) return ""
            val rel = data.getJSONObject(0).optJSONObject("relationships")
            val cid = rel?.optJSONObject("catalog")
                ?.optJSONArray("data")
                ?.optJSONObject(0)
                ?.optString("id", "")
                .orEmpty()
            if (isCatalogArtistId(cid)) cid else ""
        } catch (e: Throwable) {
            Logx.w(TAG, "libraryArtistCatalogId failed $clean: ${e.message}")
            ""
        }
    }

    /**
     * 取歌词原始 JSON（拿不到返回 null）。
     *
     * ## 逐字歌词是**独立的资源路径**，不是查询参数
     *
     * 这一点踩过坑：一直以为要靠 `l[lyrics]=...` 换取值，于是把
     * `ttml` / `syllable` / `syllable-lyrics` / `syllableLyrics` / 数组形式
     * 全试了一遍 —— 响应**逐字节完全一样**（服务端直接忽略这些值）。
     *
     * 真正的两个资源是：
     * ```
     * GET /v1/catalog/{storefront}/songs/{id}/syllable-lyrics   → 逐字
     *      type=syllable-lyrics、itunes:timing="Word"、<p> 里带 <span begin end>
     * GET /v1/catalog/{storefront}/songs/{id}/lyrics?l[lyrics]=ttml  → 逐行
     *      type=lyrics、itunes:timing="Line"、<p> 里只有整行文本
     * ```
     * 所以先请求 `syllable-lyrics`，它 404（该曲没有逐字）时再退回行级。
     *
     * 资料库歌曲（`i.xxx`）内部接口不认，先用 [librarySongCatalogId] 换成
     * catalog id；万一换不到，再退回 `/v1/me/library/songs/{id}/lyrics`。
     *
     * 纯音乐/未收录歌词会 404 —— 返回 null，不抛异常。
     */
    fun getLyricsJson(songId: String, isLibrary: Boolean): String? {
        if (songId.isEmpty()) return null
        val sf = if (storefront.isNotEmpty()) storefront else "us"

        val catalogId = if (isLibrary) librarySongCatalogId(songId) else songId
        if (catalogId.isNotEmpty()) {
            // ① 逐字（卡拉OK）—— 优先，能拿到就用它
            tryAmpGet("/v1/catalog/$sf/songs/$catalogId/syllable-lyrics")?.let { return it }
            // ② 退回逐行
            tryAmpGet("/v1/catalog/$sf/songs/$catalogId/lyrics?l%5Blyrics%5D=ttml")?.let { return it }
        }
        // 【不要再退回 /v1/me/library/songs/{id}/...】
        // 实测资料库资源根本没有这两个 relationship，只会白打两次 400：
        //   /v1/me/library/songs/{id}/syllable-lyrics → 400 No relationship found
        //   /v1/me/library/songs/{id}/lyrics          → 400 No relationship found
        // 拿不到 catalog id 就直接认为没有歌词，交给上层显示「暂无歌词」。
        return null
    }

    /** 和 [ampGet] 一样，但非 200 时返回 null 而不是抛异常（歌词缺失是常态）。 */
    private fun tryAmpGet(path: String): String? {
        return try {
            val r = ampRequest(path, "GET")
            if (r.code != 200) {
                Logx.w(TAG, "歌词接口 HTTP ${r.code} @ $path")
                null
            } else {
                r.text
            }
        } catch (e: Throwable) {
            Logx.w(TAG, "歌词接口异常 @ $path: ${e.message}")
            null
        }
    }

    /** 目录歌曲 id → 其关联的全部目录艺人（支持多艺人合作曲目与跨区回落）。 */
    fun getCatalogSongArtists(catalogSongId: String): List<AppleArtist> {
        val cleanSongId = catalogSongId.trim()
        if (cleanSongId.isEmpty() || cleanSongId.startsWith("i.")) return emptyList()
        val userSf = effectiveStorefront()
        val tryStorefronts = LinkedHashSet<String>().apply {
            add(userSf)
            if (userSf != "cn") add("cn")
            if (userSf != "us") add("us")
        }
        for (trySf in tryStorefronts) {
            try {
                val data = JSONObject(
                    ampGet("/v1/catalog/$trySf/songs/$cleanSongId?include=artists&l=${langTag(trySf)}")
                ).optJSONArray("data") ?: continue
                if (data.length() == 0) continue
                val artistsObj = data.getJSONObject(0)
                    .optJSONObject("relationships")
                    ?.optJSONObject("artists")
                    ?: continue
                val parsed = pickArtists(artistsObj, "data").filter { isCatalogArtistId(it.id) }
                if (parsed.isNotEmpty()) return parsed
            } catch (e: Throwable) {
                Logx.w(TAG, "getCatalogSongArtists failed $cleanSongId ($trySf): ${e.message}")
            }
        }
        return emptyList()
    }

    /** 目录歌曲 id → 其主艺人（目录艺人 id）。 */
    fun getCatalogSongArtistId(catalogSongId: String): String =
        getCatalogSongArtists(catalogSongId).firstOrNull()?.id.orEmpty()

    /**
     * 批量：目录歌曲 id → 这首歌的主艺人（含官方头像）。
     *
     * 用途：资料库歌曲里有 `playParams.catalogId`，但资料库接口不返回艺人头像；
     * 一次请求最多 100 个目录歌曲 id，返回的 `relationships.artists` 就带
     * `attributes.artwork`（Apple Music 官方艺人图），整库只要二三十次请求。
     */
    fun catalogArtistsForSongs(songIds: List<String>): Map<String, AppleArtist> {
        val out = HashMap<String, AppleArtist>()
        if (songIds.isEmpty()) return out
        return try {
            val ids = songIds.joinToString(",")
            val data = JSONObject(
                ampGet("/v1/catalog/$storefront/songs?ids=$ids&include=artists&l=${langTag()}")
            ).optJSONArray("data") ?: return out
            for (i in 0 until data.length()) {
                val it = data.getJSONObject(i)
                val id = it.optString("id", "")
                if (id.isEmpty()) continue
                val a = it.optJSONObject("relationships")?.optJSONObject("artists")
                    ?.optJSONArray("data")?.optJSONObject(0) ?: continue
                val attrs = a.optJSONObject("attributes") ?: JSONObject()
                val artist = AppleArtist()
                artist.id = a.optString("id", "")
                artist.name = ChineseText.toSimplified(attrs.optString("name", ""))
                artist.artworkUrl = bigArtwork(attrs.optJSONObject("artwork")?.optString("url", "") ?: "")
                out[id] = artist
            }
            out
        } catch (e: Throwable) {
            Logx.w(TAG, "catalogArtistsForSongs failed: ${e.message}")
            out
        }
    }

    /** 一次请求同时拿到专辑主艺人的 id / 名称 / 头像。 */
    fun catalogAlbumArtist(albumId: String): AppleArtist? {
        if (albumId.isEmpty()) return null
        return try {
            val data = JSONObject(ampGet("/v1/catalog/$storefront/albums/$albumId?include=artists&l=${langTag()}"))
                .optJSONArray("data") ?: return null
            if (data.length() == 0) return null
            val a = data.getJSONObject(0).optJSONObject("relationships")?.optJSONObject("artists")
                ?.optJSONArray("data")?.optJSONObject(0) ?: return null
            val attrs = a.optJSONObject("attributes") ?: JSONObject()
            val out = AppleArtist()
            out.id = a.optString("id", "")
            out.name = ChineseText.toSimplified(attrs.optString("name", ""))
            out.artworkUrl = bigArtwork(attrs.optJSONObject("artwork")?.optString("url", "") ?: "")
            if (out.id.isEmpty()) null else out
        } catch (e: Throwable) {
            Logx.w(TAG, "catalogAlbumArtist failed $albumId: ${e.message}")
            null
        }
    }

    /** 目录歌曲详情（补全元数据）。 */
    fun getCatalogSong(songId: String): AppleSong? {
        val txt = ampGet("/v1/catalog/$storefront/songs/$songId?l=en-US&include=albums,artists")
        val page = parseSongs(txt, false)
        return page.items.firstOrNull()
    }

    /** 电台曲目显示元数据优先使用国区简体中文，没有本地化时退回当前 storefront 语言。 */
    fun getCatalogSongLocalized(songId: String): AppleSong? {
        if (songId.isBlank()) return null
        val sourceSong = try {
            parseSongs(
                ampGet(
                    "/v1/catalog/$storefront/songs/$songId" +
                        "?l=${langTag()}&include=albums,artists"
                ),
                false
            ).items.firstOrNull()
        } catch (error: Exception) {
            Logx.w(TAG, "catalog song lookup failed for $songId: ${error.message}")
            null
        }
        if (sourceSong == null) {
            val cnSong = try {
                parseSongs(
                    ampGet(
                        "/v1/catalog/cn/songs/$songId" +
                            "?l=zh-Hans-CN&include=albums,artists"
                    ),
                    false
                ).items.firstOrNull()
            } catch (error: Exception) {
                Logx.w(TAG, "Chinese catalog song lookup failed for $songId: ${error.message}")
                null
            }
            return cnSong?.takeIf {
                storefront == "cn" || hasHanCharacters(it.name + it.artistName)
            }
        }
        if (storefront == "cn") return sourceSong
        localizeCatalogSongs(
            mutableListOf(sourceSong),
            catalogStorefront = "cn",
            resolveMissingByIsrc = true
        )
        return sourceSong
    }

    private fun hasHanCharacters(text: String): Boolean =
        text.any { it in '\u3400'..'\u9fff' }

    /** 把一首目录歌曲加入用户的 Apple Music 资料库。 */
    fun addCatalogSongToLibrary(songId: String): Boolean {
        if (songId.isEmpty()) return false
        val enc = URLEncoder.encode(songId, "UTF-8")
        val path = "/v1/me/library?ids%5Bsongs%5D=$enc"
        return try {
            val r = ampRequest(
                path = path,
                method = "POST",
                extraHeaders = mapOf(
                    "Content-Type" to "application/json",
                    "media-user-token" to userToken
                ),
                body = "{}".toByteArray(Charsets.UTF_8),
                readTimeoutMs = 20000
            )
            if (r.code in 200..299) {
                Logx.i(TAG, "song added to library (${r.code}): $songId")
                true
            } else {
                Logx.w(TAG, "add song failed HTTP ${r.code}: ${r.text.take(200)}")
                false
            }
        } catch (e: Throwable) {
            Logx.w(TAG, "add song exception: ${e.message}")
            false
        }
    }

    /** 使用 Apple Music 网页端接口切换目录歌曲的收藏状态（含 401 自动刷新重试）。 */
    fun setCatalogSongFavorite(songId: String, favorite: Boolean) {
        require(songId.matches(Regex("[A-Za-z0-9._-]+"))) { "无效的歌曲 ID" }
        val encodedId = URLEncoder.encode(songId, "UTF-8")
        val path = "/v1/me/favorites?art%5Burl%5D=f&ids%5Bsongs%5D=$encodedId" +
            "&l=${langTag()}&platform=web"
        val response = ampRequest(
            path = path,
            method = if (favorite) "POST" else "DELETE",
            extraHeaders = mapOf("media-user-token" to userToken)
        )
        if (response.code !in 200..299) {
            throw IllegalStateException(
                "${if (favorite) "收藏" else "取消收藏"}失败，HTTP " +
                    "${response.code}：${response.text.take(300)}"
            )
        }
        Logx.i(TAG, "catalog song ${if (favorite) "favorited" else "unfavorited"} (${response.code}): $songId")
    }

    fun addCatalogAlbumToLibrary(albumId: String): Boolean {
        if (albumId.isEmpty()) return false
        val enc = URLEncoder.encode(albumId, "UTF-8")
        val path = "/v1/me/library?ids%5Balbums%5D=$enc"
        return try {
            val r = ampRequest(
                path = path,
                method = "POST",
                extraHeaders = mapOf(
                    "Content-Type" to "application/json",
                    "media-user-token" to userToken
                ),
                body = "{}".toByteArray(Charsets.UTF_8),
                readTimeoutMs = 20000
            )
            if (r.code in 200..299) {
                Logx.i(TAG, "album added to library (${r.code}): $albumId")
                true
            } else {
                Logx.w(TAG, "add album failed HTTP ${r.code}: ${r.text.take(200)}")
                false
            }
        } catch (e: Throwable) {
            Logx.w(TAG, "add album exception: ${e.message}")
            false
        }
    }

    /** 结构化解析资料库专辑目录 ID（不再夹带 include=tracks 导致把曲目 ID 误判为专辑 ID）。 */
    fun libraryAlbumCatalogIds(): Set<String> {
        val ids = HashSet<String>()
        var nextPath: String? = "/v1/me/library/albums?limit=100&offset=0&l=en-US"
        var guard = 0
        while (!nextPath.isNullOrBlank() && guard < 50) {
            val raw = try {
                ampGet(nextPath)
            } catch (_: Throwable) {
                break
            }
            val root = JSONObject(raw)
            val data = root.optJSONArray("data") ?: break
            for (i in 0 until data.length()) {
                val item = data.optJSONObject(i) ?: continue
                val cid = item.optJSONObject("attributes")
                    ?.optJSONObject("playParams")
                    ?.optString("catalogId", "")
                    .orEmpty()
                if (cid.isNotBlank()) ids.add(cid)
            }
            val next = root.optString("next", "")
            nextPath = next.takeIf { it.isNotBlank() }
            guard++
        }
        Logx.i(TAG, "library album catalogIds=${ids.size}")
        return ids
    }

    // ─────────────────────────── 播放资源 ───────────────────────────

    fun getWebPlayback(songId: String, isLibrary: Boolean): WebPlaybackInfo {
        ensureReady()
        val body = JSONObject().apply {
            if (isLibrary) put("universalLibraryId", songId) else put("salableAdamId", songId)
            put("language", "en-US")
        }.toString().toByteArray(Charsets.UTF_8)

        fun postOnce(): Http.Response {
            val h = LinkedHashMap(headers(true))
            h["Content-Type"] = "application/json"
            h["X-Apple-Music-User-Token"] = userToken
            return Http.request(
                url = AppleConst.WEBPLAYBACK,
                method = "POST",
                headers = h,
                body = body,
                connectTimeoutMs = 15000,
                readTimeoutMs = 30000,
                retryNonIdempotent = true
            )
        }

        var r = postOnce()
        if (r.code == 401) {
            Logx.w(TAG, "webPlayback HTTP 401，刷新 developer token 并重试")
            refreshDeveloperToken(force = true)
            r = postOnce()
        }
        if (r.code == 401 || r.code == 403) {
            AuthSessionGuard.reportAuthFailure(this, r.code, "webPlayback")
        }
        if (r.code != 200) {
            throw RuntimeException("webPlayback HTTP ${r.code}: ${r.text.take(200)}")
        }
        val root = JSONObject(r.text)
        val list = root.optJSONArray("songList") ?: JSONArray()
        val info = WebPlaybackInfo()
        info.songId = songId

        if (list.length() == 0) {
            val fail = root.optInt("failureType", 0)
            val msg = root.optString("customerMessage", "")
            val lower = msg.lowercase(Locale.ROOT)
            if (fail == 1004 || fail == 3003 || lower.contains("sign in") || lower.contains("session")) {
                AuthSessionGuard.reportAuthFailure(this, 401, "webPlayback:$fail")
            }
            val friendly = when {
                lower.contains("explicit") || lower.contains("parental") || lower.contains("restriction") ->
                    "该歌曲受内容分级/少儿模式限制，无法播放"
                fail == 3077 -> "这首歌已从 Apple Music 下架，无法播放"
                fail == 1010 -> "这首歌没有可用的目录 ID（可能未在你所在区服上架）"
                fail == 0 -> msg.ifEmpty { "该歌曲没有可用的音频资源" }
                else -> msg.ifEmpty { "该歌曲没有可用的音频资源（failureType=$fail）" }
            }
            throw RuntimeException(friendly)
        }

        val first = list.optJSONObject(0)
        if (first != null) {
            info.songId = first.optString("songId", songId)
            val assets = first.optJSONArray("assets") ?: JSONArray()
            val out = ArrayList<AppleAsset>(assets.length())
            for (i in 0 until assets.length()) {
                val a = assets.optJSONObject(i) ?: continue
                out.add(AppleAsset(a.optString("flavor", ""), a.optString("URL", "")))
            }
            info.assets = out
        }
        return info
    }

    fun getPlayAssets(songId: String): PlayAssetInfo {
        val enc = URLEncoder.encode(songId, "UTF-8")
        val path = "/v1/play/assets?id=$enc&kind=song&includeLicenseUrls=true" +
            "&hlsEncryption=CBC&hlsProfile=enhancedHls"
        val info = PlayAssetInfo()
        try {
            val results = JSONObject(ampGet(path)).optJSONObject("results") ?: return info
            val arr = results.optJSONArray("assets") ?: return info
            val a = arr.optJSONObject(0) ?: return info
            info.hlsUrl = a.optString("url", "")
            info.keyServerUrl = a.optString("keyServerUrl", "")
            info.widevineCertUrl = a.optString("widevineKeyCertificateUrl", "")
            info.fairPlayCertUrl = a.optString("fairPlayKeyCertificateUrl", "")
        } catch (e: Throwable) {
            Logx.w(TAG, "getPlayAssets failed: ${e.message}")
        }
        return info
    }

    /** 下载任意 URL 为字节（HLS 清单 / 分片）。 */
    fun downloadBytes(url: String): ByteArray = downloadRange(url, -1, -1)

    /** 带 Range 的下载（不向媒体 CDN 泄漏账号令牌）。 */
    fun downloadRange(
        url: String,
        start: Int,
        end: Int,
        onBytesRead: ((downloadedBytes: Long, totalBytes: Long) -> Unit)? = null
    ): ByteArray = Http.getBytes(url, mediaHeaders(), start, end, 60000, onBytesRead)

    /** 下载文本（m3u8）。 */
    fun downloadText(url: String): String = String(downloadBytes(url), Charsets.UTF_8)

    fun getLicense(challengeB64: String, uri: String, adamId: String): String {
        val body = JSONObject().apply {
            put("challenge", challengeB64)
            put("key-system", "com.widevine.alpha")
            put("uri", uri)
            put("adamId", adamId)
            put("isLibrary", false)
            put("user-initiated", true)
        }.toString()
        val text = com.applemusic.android.drm.AppleMusicMediaDrmCallback.postAppleLicenseWithRetry(
            api = this,
            targetUrl = AppleConst.LICENSE,
            jsonBody = body
        )
        return com.applemusic.android.drm.AppleMusicMediaDrmCallback.extractLicenseBase64(text)
            ?: throw RuntimeException("license 响应异常: ${text.take(200)}")
    }

    // ─────────────────────────── JSON → 模型 ───────────────────────────

    private fun parseSongs(txt: String, isLibrary: Boolean): PageResult<AppleSong> {
        val root = JSONObject(txt)
        val page = PageResult<AppleSong>()
        page.items = pickSongs(root, "data", isLibrary)
        val meta = root.optJSONObject("meta")
        if (meta != null) page.total = meta.optInt("total", 0)
        page.next = root.optString("next", "")
        return page
    }

    private fun parseAlbums(txt: String, isLibrary: Boolean): PageResult<AppleAlbum> {
        val root = JSONObject(txt)
        val page = PageResult<AppleAlbum>()
        page.items = pickAlbums(root, "data", isLibrary)
        root.optJSONObject("meta")?.let { page.total = it.optInt("total", 0) }
        page.next = root.optString("next", "")
        return page
    }

    private fun parsePlaylists(txt: String): PageResult<ApplePlaylist> {
        val root = JSONObject(txt)
        val page = PageResult<ApplePlaylist>()
        page.items = pickPlaylists(root, "data")
        root.optJSONObject("meta")?.let { page.total = it.optInt("total", 0) }
        page.next = root.optString("next", "")
        return page
    }

    private fun pickSongs(root: JSONObject, key: String, isLibrary: Boolean): MutableList<AppleSong> {
        val out = ArrayList<AppleSong>()
        val data = root.optJSONArray(key) ?: return out
        for (i in 0 until data.length()) {
            val it = data.optJSONObject(i) ?: continue
            val attrs = it.optJSONObject("attributes") ?: JSONObject()
            val s = AppleSong()
            s.id = it.optString("id", "")
            s.name = ChineseText.toSimplified(attrs.optString("name", ""))
            s.artistName = ChineseText.toSimplified(attrs.optString("artistName", ""))
            s.albumName = ChineseText.toSimplified(attrs.optString("albumName", ""))
            s.isrc = attrs.optString("isrc", "")
            val relationships = it.optJSONObject("relationships")
            s.albumId = relationships?.optJSONObject("albums")
                ?.optJSONArray("data")?.optJSONObject(0)?.optString("id", "").orEmpty()
            val artistsArr = relationships?.optJSONObject("artists")?.optJSONArray("data")
            if (artistsArr != null && artistsArr.length() > 0) {
                val parsedArtists = ArrayList<Pair<String, String>>(artistsArr.length())
                for (ai in 0 until artistsArr.length()) {
                    val aObj = artistsArr.optJSONObject(ai) ?: continue
                    val aid = aObj.optString("id", "")
                    val aname = ChineseText.toSimplified(
                        aObj.optJSONObject("attributes")?.optString("name", "").orEmpty()
                    )
                    if (aid.isNotBlank() || aname.isNotBlank()) {
                        parsedArtists.add(aid to aname)
                    }
                }
                s.artists = parsedArtists
                // 资料库接口返回的 relationships.artists.id 为 r.xxx，绝不能当作目录艺人 ID 持久化
                s.artistId = parsedArtists.firstOrNull { isCatalogArtistId(it.first) }?.first.orEmpty()
            }
            s.trackNumber = attrs.optInt("trackNumber", 0)
            s.discNumber = attrs.optInt("discNumber", 0)
            s.isLibrary = isLibrary
            s.durationMs = attrs.optLong("durationInMillis", 0)
            val rd = attrs.optString("releaseDate", "")
            if (rd.length >= 4) s.year = rd.substring(0, 4).toIntOrNull() ?: 0
            s.artworkUrl = bigArtwork(attrs.optJSONObject("artwork")?.optString("url", "") ?: "")
            val genres = attrs.optJSONArray("genreNames")
            if (genres != null && genres.length() > 0) {
                val parts = ArrayList<String>()
                for (g in 0 until genres.length()) {
                    val v = genres.optString(g, "")
                    if (v.isNotEmpty()) parts.add(v)
                }
                s.genre = parts.joinToString("|")
            }
            val traits = attrs.optJSONArray("audioTraits")
            if (traits != null) {
                val t = ArrayList<String>()
                for (g in 0 until traits.length()) t.add(traits.optString(g, ""))
                s.audioTraits = t
            }
            val pp = attrs.optJSONObject("playParams")
            if (pp != null) {
                val cid = pp.optString("catalogId", "")
                if (cid.isNotEmpty()) {
                    s.catalogId = cid
                    if (!isLibrary) s.id = cid
                }
            }
            s.inFavorites = extractInFavorites(attrs)
            out.add(s)
        }
        notifyObservedSongFavorites(out)
        return out
    }

    /** 兼容 Apple Music `attributes.inFavorites` 与旧版 `attributes.personalRating == 1`。 */
    private fun extractInFavorites(attrs: JSONObject): Boolean? {
        if (attrs.has("inFavorites") && !attrs.isNull("inFavorites")) {
            return attrs.optBoolean("inFavorites")
        }
        if (attrs.has("personalRating") && !attrs.isNull("personalRating")) {
            return attrs.optInt("personalRating", 0) == 1
        }
        return null
    }

    private fun notifyObservedSongFavorites(songs: List<AppleSong>) {
        if (songs.isEmpty() || onSongFavoritesObserved == null) return
        val observed = LinkedHashMap<String, Boolean>()
        for (s in songs) {
            val fav = s.inFavorites ?: continue
            val catId = s.catalogId.ifBlank { s.id.takeUnless { it.startsWith("i.") }.orEmpty() }
            if (catId.isNotBlank()) {
                observed[catId] = fav
            }
        }
        if (observed.isNotEmpty()) {
            notifySongFavoritesMap(observed)
        }
    }

    private fun notifySongFavoritesMap(observed: Map<String, Boolean>) {
        if (observed.isEmpty()) return
        try {
            onSongFavoritesObserved?.invoke(observed)
        } catch (e: Throwable) {
            Logx.w(TAG, "onSongFavoritesObserved 回调异常：${e.message}")
        }
    }

    private fun pickAlbums(root: JSONObject, key: String, isLibrary: Boolean): MutableList<AppleAlbum> {
        val out = ArrayList<AppleAlbum>()
        val data = root.optJSONArray(key) ?: return out
        for (i in 0 until data.length()) {
            val it = data.optJSONObject(i) ?: continue
            val attrs = it.optJSONObject("attributes") ?: JSONObject()
            val a = AppleAlbum()
            a.id = it.optString("id", "")
            a.name = ChineseText.toSimplified(attrs.optString("name", ""))
            a.artistName = ChineseText.toSimplified(attrs.optString("artistName", ""))
            val rels = it.optJSONObject("relationships")
            val relArtistId = rels
                ?.optJSONObject("artists")
                ?.optJSONArray("data")
                ?.optJSONObject(0)
                ?.optString("id", "")
                .orEmpty()
            if (isCatalogArtistId(relArtistId)) {
                a.artistId = relArtistId
            }
            a.catalogId = attrs.optJSONObject("playParams")?.optString("catalogId", "").orEmpty()
                .ifBlank {
                    rels?.optJSONObject("catalog")
                        ?.optJSONArray("data")
                        ?.optJSONObject(0)
                        ?.optString("id", "")
                        .orEmpty()
                }
            a.isLibrary = isLibrary
            a.trackCount = attrs.optInt("trackCount", 0)
            a.isSingle = attrs.optBoolean("isSingle", false)
            a.artworkUrl = bigArtwork(attrs.optJSONObject("artwork")?.optString("url", "") ?: "")
            val rd = attrs.optString("releaseDate", "")
            a.releaseDate = rd
            if (rd.length >= 4) a.year = rd.substring(0, 4).toIntOrNull() ?: 0
            out.add(a)
        }
        return out
    }

    private fun pickPlaylists(root: JSONObject, key: String): MutableList<ApplePlaylist> {
        val out = ArrayList<ApplePlaylist>()
        val data = root.optJSONArray(key) ?: return out
        for (i in 0 until data.length()) {
            val it = data.optJSONObject(i) ?: continue
            val attrs = it.optJSONObject("attributes") ?: JSONObject()
            val p = ApplePlaylist()
            p.id = it.optString("id", "")
            p.name = ChineseText.toSimplified(attrs.optString("name", ""))
            p.description = attrs.optJSONObject("description")?.optString("short", "").orEmpty()
                .ifBlank { attrs.optJSONObject("description")?.optString("standard", "").orEmpty() }
                .ifBlank { attrs.optString("curatorName", "") }
            p.trackCount = attrs.optInt("trackCount", 0)
            p.artworkUrl = bigArtwork(attrs.optJSONObject("artwork")?.optString("url", "") ?: "")
            out.add(p)
        }
        return out
    }

    private fun pickArtists(root: JSONObject, key: String): MutableList<AppleArtist> {
        val out = ArrayList<AppleArtist>()
        val data = root.optJSONArray(key) ?: return out
        for (i in 0 until data.length()) {
            val it = data.optJSONObject(i) ?: continue
            val attrs = it.optJSONObject("attributes") ?: JSONObject()
            val a = AppleArtist()
            a.id = it.optString("id", "")
            a.name = ChineseText.toSimplified(attrs.optString("name", ""))
            a.artworkUrl = extractArtistArtwork(attrs)
            a.genreNames = attrs.optJSONArray("genreNames")?.let { genres ->
                (0 until genres.length())
                    .map { index -> genres.optString(index, "").trim() }
                    .filter(String::isNotBlank)
            }.orEmpty()
            out.add(a)
        }
        return out
    }

    private fun pickStations(root: JSONObject, key: String): MutableList<AppleStation> {
        val out = ArrayList<AppleStation>()
        val data = root.optJSONArray(key) ?: return out
        for (i in 0 until data.length()) {
            val it = data.optJSONObject(i) ?: continue
            val id = it.optString("id", "").trim()
            if (id.isEmpty()) continue
            val attrs = it.optJSONObject("attributes") ?: JSONObject()
            val name = ChineseText.toSimplified(attrs.optString("name", "").trim())
            if (name.isEmpty()) continue
            val subtitle = ChineseText.toSimplified(
                attrs.optJSONObject("editorialNotes")?.optString("short", "").orEmpty()
                    .ifBlank { attrs.optString("stationProviderName", "") }
                    .trim()
            )
            out.add(
                AppleStation(
                    id = id,
                    name = name,
                    artworkUrl = bigArtwork(attrs.optJSONObject("artwork")?.optString("url", "").orEmpty()),
                    subtitle = subtitle,
                    isLive = attrs.optBoolean("isLive", false)
                )
            )
        }
        return out
    }

    private fun parseTopResults(topObj: JSONObject?, storefront: String): MutableList<AppleTopResult> {
        val out = ArrayList<AppleTopResult>()
        val data = topObj?.optJSONArray("data") ?: return out
        for (i in 0 until data.length()) {
            val item = data.optJSONObject(i) ?: continue
            parseTopResultObject(item, storefront)?.let(out::add)
        }
        return out
    }

    private fun parseTopResultObject(obj: JSONObject, storefront: String): AppleTopResult? {
        val type = obj.optString("type", "").lowercase(Locale.ROOT)
        val wrap = JSONObject().put("data", JSONArray().put(obj))
        return when (type) {
            "artists" -> {
                val a = pickArtists(wrap, "data").firstOrNull { it.id.isNotBlank() && it.name.isNotBlank() } ?: return null
                AppleTopResult(kind = "artists", artist = a)
            }
            "albums" -> {
                val a = pickAlbums(wrap, "data", false).firstOrNull { it.id.isNotBlank() && it.name.isNotBlank() } ?: return null
                a.catalogStorefront = storefront
                AppleTopResult(kind = "albums", album = a)
            }
            "songs" -> {
                val s = pickSongs(wrap, "data", false).firstOrNull { it.id.isNotBlank() && it.name.isNotBlank() } ?: return null
                AppleTopResult(kind = "songs", song = s)
            }
            "playlists" -> {
                val p = pickPlaylists(wrap, "data").firstOrNull { it.id.isNotBlank() && it.name.isNotBlank() } ?: return null
                p.isLibrary = false
                AppleTopResult(kind = "playlists", playlist = p)
            }
            "stations" -> {
                val st = pickStations(wrap, "data").firstOrNull { it.id.isNotBlank() && it.name.isNotBlank() } ?: return null
                AppleTopResult(kind = "stations", station = st)
            }
            else -> null
        }
    }

    private fun extractArtistArtwork(attrs: JSONObject): String {
        val primary = attrs.optJSONObject("artwork")?.optString("url", "").orEmpty()
        if (primary.isNotBlank()) return bigArtwork(primary)
        val editorial = attrs.optJSONObject("editorialArtwork") ?: return ""
        for (slot in listOf(
            "storeFlowcase",
            "centeredFullscreenBackground",
            "subscriptionHero",
            "bannerUber",
            "vip"
        )) {
            val url = editorial.optJSONObject(slot)?.optString("url", "").orEmpty()
            if (url.isNotBlank()) return bigArtwork(url)
        }
        return ""
    }

    /** Apple 的封面 URL 模板替换成 600x600。 */
    fun bigArtwork(url: String): String {
        if (url.isEmpty()) return ""
        return url.replace("{w}", "600").replace("{h}", "600").replace("{f}", "jpg")
    }

    // ═══════════════════ 主页 / 新发现 / 广播 ═══════════════════

    /**
     * **主页**：个性化推荐货架。
     *
     * 参数与网页版 listen-now 请求保持一致；资源以 JSON:API resource map 返回，
     * 卡片内容及推荐理由由 [parseShelves] 从 resources 中解析。
     */
    private fun formatTimezoneOffset(): String {
        val offsetMs = TimeZone.getDefault().getOffset(System.currentTimeMillis())
        val sign = if (offsetMs >= 0) "+" else "-"
        val totalMinutes = abs(offsetMs) / 60_000
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        return String.format(Locale.US, "%s%02d:%02d", sign, hours, minutes)
    }

    fun getRecommendations(): List<Shelf> {
        val timezone = formatTimezoneOffset()
        val types = listOf(
            "activities", "albums", "apple-curators", "artists", "concerts", "curators",
            "editorial-items", "library-albums", "library-playlists", "music-movies",
            "music-videos", "playlists", "social-profiles", "social-upsells", "songs",
            "stations", "tv-episodes", "tv-shows", "uploaded-audios", "uploaded-videos"
        ).joinToString("%2C")
        val path = "/v1/me/recommendations?art%5Burl%5D=f" +
            "&displayFilter%5Bkind%5D=" +
            "MusicCircleCoverShelf%2CMusicConcertsEmptyShelf%2CMusicCoverGrid%2C" +
            "MusicCoverShelf%2CMusicNotesHeroShelf%2CMusicSocialCardShelf%2C" +
            "MusicSuperHeroShelf" +
            "&extend=editorialArtwork%2CeditorialVideo%2CplainEditorialCard%2CplainEditorialNotes" +
            "&extend%5Bplaylists%5D=artistNames" +
            "&extend%5Bstations%5D=airTime%2CsupportsAirTimeUpdates" +
            "&fields%5Bartists%5D=name%2Cartwork%2Curl" +
            "&format%5Bresources%5D=map" +
            "&include%5Balbums%5D=artists" +
            "&include%5Blibrary-playlists%5D=catalog" +
            "&include%5Bpersonal-recommendation%5D=primary-content" +
            "&include%5Bstations%5D=radio-show" +
            "&l=${langTag()}" +
            "&meta%5Bstations%5D=inflectionPoints" +
            "&name=listen-now" +
            "&omit%5Bresource%5D=autos" +
            "&platform=web" +
            "&timezone=${URLEncoder.encode(timezone, "UTF-8")}" +
            "&types=$types" +
            "&with=library"
        val txt = ampGet(path)
        return parseShelves(JSONObject(txt))
    }

    /** 请求网页版实际使用的个性电台 next-tracks 接口（含 401 自动刷新重试）。 */
    fun probeStationNextTracks(stationId: String, limit: Int? = null): StationProbeResponse {
        require(stationId.matches(Regex("[A-Za-z0-9._-]+"))) { "无效的电台 ID" }
        require(limit == null || limit in 1..20) { "电台歌曲数量必须在 1 到 20 之间" }
        val path = "/v1/me/stations/next-tracks/$stationId" +
            (limit?.let { "?limit=$it" } ?: "")
        val response = ampRequest(
            path = path,
            method = "POST",
            extraHeaders = mapOf("media-user-token" to userToken)
        )
        return StationProbeResponse(path, response.code, response.text)
    }

    fun getCharts(): List<Shelf> {
        val sf = effectiveStorefront()
        val txt = ampGet("/v1/catalog/$sf/charts?types=songs,albums,playlists&limit=20&l=${langTag(sf)}")
        val results = JSONObject(txt).optJSONObject("results") ?: return emptyList()
        val out = ArrayList<Shelf>(3)
        for (type in listOf("songs", "albums", "playlists")) {
            val arr = results.optJSONArray(type) ?: continue
            if (arr.length() == 0) continue
            val chart = arr.optJSONObject(0) ?: continue
            val items = parseItems(chart.optJSONArray("data"))
            if (items.isEmpty()) continue
            out.add(
                Shelf(
                    id = "chart-$type",
                    title = chart.optString("name", "").ifEmpty { chartTitle(type) },
                    subtitle = "排行榜",
                    kind = "MusicCoverShelf",
                    items = items
                )
            )
        }
        return out
    }

    private fun chartTitle(type: String) = when (type) {
        "songs" -> "热门歌曲"
        "albums" -> "热门专辑"
        "playlists" -> "热门歌单"
        else -> "排行榜"
    }

    private fun parseShelves(root: JSONObject): List<Shelf> {
        val data = root.optJSONArray("data") ?: return emptyList()
        val resources = root.optJSONObject("resources") ?: JSONObject()
        val out = ArrayList<Shelf>(data.length())
        for (i in 0 until data.length()) {
            val reference = data.optJSONObject(i) ?: continue
            val s = resolveResource(reference, resources)
            val attrs = s.optJSONObject("attributes") ?: JSONObject()

            // 标题：网页版是 {"stringForDisplay":"..."}，有时直接是字符串。
            // 【坑】不能直接用 optString("title")：当 title 是对象时，
            // org.json 会把整个对象 toString() 出来，界面上就会显示
            // {"stringForDisplay":"专属推荐歌单"} 这种原始 JSON。
            val titleRaw = attrs.opt("title")
            val title = when (titleRaw) {
                is JSONObject -> titleRaw.optString("stringForDisplay", "")
                is String -> titleRaw
                else -> attrs.optString("name", "")
            }
            if (title.isEmpty()) continue

            val items = parseItems(
                s.optJSONObject("relationships")?.optJSONObject("contents")?.optJSONArray("data"),
                resources
            )
            if (items.isEmpty()) continue

            // display.kind（MusicCoverShelf / MusicNotesHeroShelf…）只是内部版式标记，
            // 不要当副标题显示给用户。副标题留空，界面会自动隐藏。
            val kind = attrs.optJSONObject("display")?.optString("kind", "") ?: ""
            out.add(
                Shelf(
                    id = s.optString("id", "shelf$i"),
                    title = title,
                    subtitle = "",
                    kind = kind,
                    items = items
                )
            )
        }
        return out
    }

    /** 把货架上的原始条目转成 [ShelfItem]（封面统一换成 600x600）。 */
    private fun parseItems(
        arr: JSONArray?,
        resources: JSONObject = JSONObject()
    ): List<ShelfItem> {
        if (arr == null) return emptyList()
        val out = ArrayList<ShelfItem>(arr.length())
        for (i in 0 until arr.length()) {
            val reference = arr.optJSONObject(i) ?: continue
            val it = resolveResource(reference, resources)
            val attrs = it.optJSONObject("attributes") ?: continue
            val type = it.optString("type", reference.optString("type", ""))
            val name = attrs.optString("name", "")
            if (name.isEmpty()) continue
            val isContainerType = type.contains("album", ignoreCase = true) ||
                type.contains("playlist", ignoreCase = true) ||
                type.equals("stations", ignoreCase = true) ||
                type.equals("artists", ignoreCase = true)
            val songLike = !isContainerType && attrs.has("artistName") &&
                (attrs.has("durationInMillis") || attrs.has("albumName"))
            val catalogId = if (isContainerType) {
                ""
            } else {
                attrs.optJSONObject("playParams")
                    ?.optString("catalogId", "")
                    .orEmpty()
                    .ifBlank {
                        it.optJSONObject("relationships")
                            ?.optJSONObject("catalog")
                            ?.optJSONArray("data")
                            ?.optJSONObject(0)
                            ?.optString("id", "")
                            .orEmpty()
                    }
            }
            val relatedCatalogId = it.optJSONObject("relationships")
                ?.optJSONObject("catalog")
                ?.optJSONArray("data")
                ?.optJSONObject(0)
                ?.optString("id", "")
                .orEmpty()
            val descriptionValue = attrs.opt("description")
            val collectionDescription = when (descriptionValue) {
                is JSONObject -> descriptionValue.optString(
                    "standard",
                    descriptionValue.optString("stringForDisplay", "")
                )
                is String -> descriptionValue
                else -> ""
            }
            val curatorId = it.optJSONObject("relationships")
                ?.optJSONObject("curator")
                ?.optJSONArray("data")
                ?.optJSONObject(0)
                ?.optString("id", "")
                .orEmpty()
            val relatedCuratorName = resources.optJSONObject("curators")
                ?.optJSONObject(curatorId)
                ?.optJSONObject("attributes")
                ?.optString("name", "")
                .orEmpty()
            val creator = attrs.optString("curatorName", "").ifBlank {
                relatedCuratorName
            }.ifBlank {
                attrs.optString("artistName", "")
            }
            val editorialVideo = attrs.optJSONObject("editorialVideo")
            val motionArtwork = editorialVideo?.optJSONObject("motionDetailTall")
                ?: editorialVideo?.optJSONObject("motionTallVideo3x4")
                ?: editorialVideo?.optJSONObject("motionDetailSquare")
            val squareMotionArtwork = editorialVideo?.optJSONObject("motionDetailSquare")
            val motionPreview = motionArtwork?.optJSONObject("previewFrame")
            val staticDetailArtwork = attrs.optJSONObject("editorialArtwork")
                ?.optJSONObject("staticDetailTall")
            val ratioSource = motionPreview ?: staticDetailArtwork
            val artworkAspectRatio = if (ratioSource != null) {
                val width = ratioSource.optDouble("width", 0.0)
                val height = ratioSource.optDouble("height", 0.0)
                if (width > 0.0 && height > 0.0) {
                    (width / height).toFloat().coerceIn(0.5f, 2f)
                } else {
                    0.75f
                }
            } else {
                0.75f
            }
            val reason = reference.optJSONObject("meta")
                ?.optJSONObject("reason")
                ?.optString("stringForDisplay", "")
                .orEmpty()
            val subtitle = when (type) {
                "albums", "songs", "library-songs" -> attrs.optString("artistName", "")
                "playlists", "library-playlists" -> attrs.optJSONArray("artistNames")
                    ?.let { names -> (0 until names.length()).map { names.optString(it) }.joinToString(", ") }
                    ?.ifBlank { attrs.optString("curatorName", "") }
                    ?: attrs.optString("curatorName", "")
                "stations" -> attrs.optString("kind", "").let { k ->
                    when (k) {
                        "user" -> "个性化电台"
                        "live" -> "直播电台"
                        "editorial" -> "编辑电台"
                        else -> "电台"
                    }
                }

                else -> ""
            }
            out.add(
                ShelfItem(
                    id = it.optString("id", ""),
                    type = type,
                    title = name,
                    subtitle = subtitle,
                    artwork = bigArtwork(attrs.optJSONObject("artwork")?.optString("url", "") ?: ""),
                    reason = reason,
                    heroArtwork = tallArtwork(
                        attrs.optJSONObject("editorialArtwork")
                            ?.optJSONObject("superHeroTall")
                            ?.optString("url", "")
                            .orEmpty()
                    ),
                    catalogId = catalogId,
                    songLike = songLike,
                    relatedCatalogId = relatedCatalogId,
                    collectionDescription = collectionDescription,
                    creator = creator,
                    trackCount = attrs.optInt("trackCount", 0),
                    updatedAt = attrs.optString("lastModifiedDate", "")
                        .ifBlank { attrs.optString("releaseDate", "") },
                    ambientVideoUrl = motionArtwork?.optString("video", "").orEmpty(),
                    ambientPreviewUrl = motionArtworkUrl(motionPreview, 600, 800),
                    ambientSquareVideoUrl = squareMotionArtwork
                        ?.optString("video", "")
                        .orEmpty(),
                    ambientSquarePreviewUrl = motionArtworkUrl(
                        squareMotionArtwork?.optJSONObject("previewFrame"),
                        600,
                        600
                    ),
                    artworkAspectRatio = artworkAspectRatio
                )
            )
        }
        return out
    }

    private fun resolveResource(reference: JSONObject, resources: JSONObject): JSONObject {
        val type = reference.optString("type", "")
        val id = reference.optString("id", "")
        return resources.optJSONObject(type)?.optJSONObject(id) ?: reference
    }

    private fun tallArtwork(url: String): String {
        if (url.isEmpty()) return ""
        return url.replace("{w}", "600")
            .replace("{h}", "800")
            .replace("{f}", "jpg")
    }

    /**
     * 获取某首目录歌曲（或专辑/艺人）对应的 Apple Music 个性化电台 ID（供 Autoplay 续播与「以此歌开电台」使用）。
     * 端点：`/v1/catalog/{storefront}/{type}/{id}/station`
     */
    fun getItemStation(type: String, id: String): String? {
        val cleanId = id.trim()
        if (cleanId.isBlank() || cleanId.startsWith("i.")) return null
        val sf = effectiveStorefront()
        return try {
            val raw = ampGet("/v1/catalog/$sf/$type/$cleanId/station?l=${langTag(sf)}")
            val data = JSONObject(raw).optJSONArray("data") ?: return null
            data.optJSONObject(0)?.optString("id", "")?.takeIf(String::isNotBlank)
        } catch (e: Throwable) {
            Logx.w(TAG, "getItemStation($type/$cleanId) 失败: ${e.message}")
            null
        }
    }

    /** 最近播放的容器（专辑、歌单、电台）：`/v1/me/recent/played`。 */
    fun getRecentlyPlayed(limit: Int = 20): List<ShelfItem> {
        val safe = limit.coerceIn(1, 30)
        val raw = ampGet("/v1/me/recent/played?limit=$safe&include=catalog&l=${langTag()}")
        val root = JSONObject(raw)
        return parseItems(root.optJSONArray("data"), root.optJSONObject("resources") ?: JSONObject())
    }

    /** 最近播放的单曲：`/v1/me/recent/played/tracks`。 */
    fun getRecentlyPlayedTracks(limit: Int = 20): List<AppleSong> {
        val safe = limit.coerceIn(1, 30)
        val base = "/v1/me/recent/played/tracks?limit=$safe&l=${langTag()}"
        val raw = ampGetPreferExtend("$base&extend=inFavorites", base)
        val songs = parseSongs(raw, false).items
        runCatching { localizeCatalogSongs(songs, "cn", resolveMissingByIsrc = false) }
        return songs
    }

    /** 最近添加到资料库的专辑/歌单：`/v1/me/library/recently-added`。 */
    fun getRecentlyAdded(limit: Int = 20, offset: Int = 0): List<ShelfItem> {
        val safe = limit.coerceIn(1, 25)
        val raw = ampGet("/v1/me/library/recently-added?limit=$safe&offset=$offset&include=catalog&l=${langTag()}")
        val root = JSONObject(raw)
        return parseItems(root.optJSONArray("data"), root.optJSONObject("resources") ?: JSONObject())
    }

    /** 资料库置顶项（Apple Music Pins）：`/v1/me/library/pins`。 */
    fun getLibraryPins(): List<ShelfItem> {
        return try {
            val raw = ampGet("/v1/me/library/pins?include=catalog&l=${langTag()}")
            val root = JSONObject(raw)
            parseItems(root.optJSONArray("data"), root.optJSONObject("resources") ?: JSONObject())
        } catch (e: Throwable) {
            Logx.w(TAG, "getLibraryPins 不可用: ${e.message}")
            emptyList()
        }
    }

    /** 最近收听过的电台：`/v1/me/recent/radio-stations`。 */
    fun getRecentRadioStations(limit: Int = 15): List<ShelfItem> {
        return try {
            val safe = limit.coerceIn(1, 25)
            val raw = ampGet("/v1/me/recent/radio-stations?limit=$safe&omit%5Bresource%5D=autos&l=${langTag()}")
            val root = JSONObject(raw)
            parseItems(root.optJSONArray("data"), root.optJSONObject("resources") ?: JSONObject())
        } catch (e: Throwable) {
            Logx.w(TAG, "getRecentRadioStations 失败: ${e.message}")
            emptyList()
        }
    }

    /**
     * 把主页货架里的「电台」挑出来，给**广播**页用。
     *
     * 个性电台曲目由服务端按需生成，常规目录关系接口未必能读取。
     * 候选端点可从独立的电台诊断页按账号实测；此列表仍只用于展示。
     */
    fun stationsFrom(shelves: List<Shelf>): List<Shelf> =
        shelves.filter { sh -> sh.items.any { it.isStation } }
            .map { sh -> Shelf(sh.id, sh.title, sh.subtitle, sh.kind, sh.items.filter { it.isStation }) }
            .filter { it.items.isNotEmpty() }
}

/** token 持久化的最小抽象（实现见 TokenStore，用 SharedPreferences）。 */
interface TokenStore {
    fun getString(key: String, def: String): String
    fun putString(key: String, value: String)
    fun remove(key: String)
}
