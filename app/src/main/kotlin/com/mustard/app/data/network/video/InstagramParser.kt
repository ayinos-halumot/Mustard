/*
 * YunX (云析) - A network drive share-link parser and high-speed downloader for Android.
 * Copyright (C) 2026 CYQawa
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.mustard.app.data.network.video

import com.mustard.app.R
import com.mustard.app.util.AppStrings
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.random.Random

/**
 * Instagram 解析器（`/p/` 图片帖、`/reel/` 视频帖）。
 *
 * 设计原则（用户明确要求）：
 * 1. **默认匿名**：不登录也能下图片和普通视频 —— 页面本身对访客可见时，媒体地址就在页面里/播放请求里；
 * 2. **登录只用来过登录墙**：命中「登录并继续 / 有年龄限制」时如实提示需要登录，不自动弹登录、不自动重试；
 * 3. **尽量降低封号风险**：只用页面可视数据 + 媒体请求，**不调私有接口**（不学第三方脚本去请求
 *    `i.instagram.com/api/v1/media/.../info/`）；带登录态时先随机等待、并在脚本里对「翻页」加随机间隔；
 *    命中「操作频繁」立即停并提示，绝不重试。
 *
 * 技术要点（2026-11 实测）：
 * - 图片：`img` 的自然宽度 ≥1000 的是帖子大图；多图轮播靠点「下一步/Next」逐张翻，脚本里按随机间隔点。
 * - 视频：`<video src>` 是 `blob:`，抓 DOM 没用；但 `performance.getEntriesByType('resource')` 能拿到
 *   真实的 `.mp4` 请求地址 —— IG 是 **DASH 分轨**（纯视频 + 纯音频两个文件），所以要用 [VideoMedia.audioUrl]
 *   交给下载器合轨（与 B 站同一套 `DashMuxer`）。这些 CDN 地址**不需要 Cookie**，但带 `oe=` 时效，需现取现用。
 * - 命名信息（作者/作者ID/文案/时间）全部来自 `og:title` / `og:description`，匿名即可得。
 */
object InstagramParser : VideoParser {

    override val platform: VideoPlatform = VideoPlatform.INSTAGRAM

    private val mediaHeaders = mapOf(
        "User-Agent" to VideoHttp.UA_CHROME,
        "Referer" to "https://www.instagram.com/"
    )

    /**
     * 网页登录后的校验：问 Instagram「我是谁」。
     *
     * ★ 默认实现只判非空，于是任何一份「页面已加载但没登录」的 Cookie 都能存成账号，
     *   账号列表里也看不到昵称（用户不知道自己登的是谁）。这里用无头 WebView 打开首页，
     *   从导航栏头像的 alt（形如 xxx 的头像 / xxx profile picture）里读出用户名。
     */
    override suspend fun validateCookie(cookie: String): String? {
        if (cookie.isBlank()) return null
        ensureCookies(cookie)
        val json = HeadlessWebView.loadAndExtract(
            url = "https://www.instagram.com/",
            userAgent = VideoHttp.UA_CHROME,
            readyCheckJs = "window.__yunxIgUserDone===true",
            extractJs = "JSON.stringify(window.__yunxIgUser)",
            timeoutMs = 20_000L,
            extraDocumentStartJs = listOf(USER_JS)
        ) ?: return null
        val user = json.trim().trim('"').trim()
        return user.takeIf { it.isNotBlank() }
    }

    /** 把传入的 Cookie 写进 WebView 的 Cookie 库（手动粘贴 Cookie 时库里是空的，必须补） */
    private fun ensureCookies(cookie: String) {
        if (cookie.isBlank()) return
        val cm = android.webkit.CookieManager.getInstance()
        for (url in listOf("https://www.instagram.com/", "https://instagram.com/")) {
            cookie.split(";").map { it.trim() }.filter { it.contains("=") }.forEach { kv ->
                cm.setCookie(url, kv + "; Path=/; Secure")
            }
        }
        cm.flush()
    }

    override suspend fun parse(link: DetectedVideoLink, cookie: String): VideoParseResult {
        // 带登录态时先随机等待：把"打开页面"的节奏做得像人（匿名则不需要）
        if (cookie.isNotBlank()) delay(900L + Random.nextLong(0, 1_200))

        // ① 丢掉分享链接里的跟踪参数（img_index/knvt/evlk/jplx 等）：带这些参数的页面常被重定向到登录墙
        val canonical = canonicalUrl(link)
        // ② 首选 embed/captioned：这个页面只渲染「本帖」，不会把推荐流 / 其它贴文的图混进来
        //    （主站页面上有很多 t51.xxxx-15 的推荐图，按全页收集会多出十几张无关图）
        val embed = canonical.trimEnd('/') + "/embed/captioned/"
        val embedObj = collect(embed)
        // ③ 视频帖在 embed 里常常只有视频轨（m86），音频轨（m78）只在主站页有 → 需要时再抓一次主站
        val needMain = embedObj == null || mediaCount(embedObj) == 0 || needsMainPage(embedObj)
        val mainObj = if (needMain) collect(canonical) else null
        val obj = embedObj ?: mainObj ?: throw VideoParseException(
            VideoParseErrorKind.UNKNOWN,
            AppStrings.get(R.string.er_ig_no_data)
        )
        when (obj.optString("error")) {
            "LOGIN_REQUIRED" -> throw VideoParseException(
                VideoParseErrorKind.UNSUPPORTED,
                AppStrings.get(R.string.er_ig_login_required)
            )
            "RATE_LIMITED" -> throw VideoParseException(
                VideoParseErrorKind.UNSUPPORTED,
                AppStrings.get(R.string.er_ig_rate_limited)
            )
            "REMOVED" -> throw VideoParseException(
                VideoParseErrorKind.NOT_FOUND,
                AppStrings.get(R.string.er_ig_removed)
            )
        }

        val ogTitle = obj.optString("ogTitle").takeUnless { it == "null" }.orEmpty()
        val ogDesc = obj.optString("ogDesc").takeUnless { it == "null" }.orEmpty()
        val ogImage = obj.optString("ogImage").takeUnless { it == "null" }.orEmpty()
        val captionText = obj.optString("cap").takeUnless { it == "null" }.orEmpty()

        fun urlsOf(o: JSONObject?, key: String): List<String> =
            o?.optJSONArray(key)?.let { arr ->
                (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
            }.orEmpty()

        // 图片只认「只有本帖」的那一页（embed 优先）；主站页的图只在前者完全没有时兜底
        val embedImages = resolveImages(mediaCandidates(embedObj))
        // ★ 用户明确要求：不要「裁切图兜底」。og:image 天生是 s640x640 方形裁切，
        //   必须先规范化成 e35 原图参数才允许用（normalizeIgImage）。
        val ogImageFallback = listOf(mainObj, embedObj, obj)
            .filterNotNull()
            .mapNotNull { normalizeIgImage(it.optString("ogImage")) }
            .distinct()
        val images = embedImages
            .ifEmpty { ogImageFallback }
            .ifEmpty { urlsOf(obj, "imgs").mapNotNull { normalizeIgImage(it) } }
        val mp4s = (urlsOf(obj, "mp4") + urlsOf(mainObj, "mp4")).distinct()

        // ① 优先「单文件渐进式 mp4」：页面 HTML 的 `video_versions` 里有 type 101/102/103，
        //    实测带 avc1 + mp4a 双轨、1.2MB/24s，直接下载即可播放 —— 不需要合轨，
        //    也就绕开了 Android MediaExtractor 对 CMAF（fMP4）分轨不兼容的问题。
        val progressive = (urlsOf(obj, "prog") + urlsOf(mainObj, "prog")).distinct()
        // ② 兜底：DASH 分轨（视频 m86 + 音频 m78），没有渐进式时才用
        val audioUrl = if (progressive.isEmpty()) mp4s.firstOrNull { isAudioTrack(it) }.orEmpty() else ""
        val directVideo = obj.optString("video").takeUnless { it == "null" }.orEmpty()
        val videoUrl = progressive.firstOrNull() ?: directVideo.takeIf { it.startsWith("http") }
            ?: mp4s.firstOrNull { !isAudioTrack(it) }.orEmpty()

        val base = "instagram"
        val medias = mutableListOf<VideoMedia>()
        images.forEachIndexed { i, url ->
            medias += VideoMedia(
                url = url,
                kind = VideoMediaKind.IMAGE,
                fileName = "${base}_${i + 1}.jpg",
                headers = mediaHeaders
            )
        }
        if (videoUrl.isNotBlank()) {
            medias += VideoMedia(
                url = videoUrl,
                kind = VideoMediaKind.VIDEO,
                fileName = "${base}_video.mp4",
                headers = mediaHeaders,
                audioUrl = audioUrl,
                audioHeaders = if (audioUrl.isNotBlank()) mediaHeaders else emptyMap()
            )
        }
        // 视频帖没有可用大图时，把封面当一张图（可下载）
        val ogOriginal = normalizeIgImage(ogImage)
        if (medias.isEmpty() && ogOriginal != null) {
            medias += VideoMedia(
                url = ogOriginal,
                kind = VideoMediaKind.IMAGE,
                fileName = "${base}_cover.jpg",
                headers = mediaHeaders
            )
        }
        if (medias.isEmpty()) {
            throw VideoParseException(
                VideoParseErrorKind.UNSUPPORTED,
                AppStrings.get(R.string.er_ig_no_media)
            )
        }

        return VideoParseResult(
            platform = platform,
            title = captionOf(ogTitle).ifBlank { captionText.lineSequence().firstOrNull().orEmpty() },
            author = authorOf(ogTitle).ifBlank { captionText.trim().substringBefore(" ").trim() },
            authorId = authorIdOf(ogDesc),
            cover = normalizeIgImage(ogImage) ?: ogImage,
            text = captionOf(ogTitle).ifBlank { captionText },
            timestampSeconds = timestampOf(ogDesc),
            url = link.url,
            medias = medias
        )
    }

    /**
     * 把 IG 的图片地址规范化成「原图」参数：去掉 stp 里的裁切（c…a）与尺寸（sWxH），只留 dst-jpg_e35。
     *
     * ★ 实测：同一条媒体路径，`s640x640` 会给 640px 方形裁切图（社交卡片规格，常切掉头/脚），
     *   `dst-jpg_e35` 给的是原图（2416x3200、1.1MB）。所以裁切/缩略参数一律不保留。
     *   签名参数（oh/oe/_nc_*）必须原样保留，否则 403。
     */
    internal fun normalizeIgImage(url: String): String? {
        if (!url.startsWith("http")) return null
        val q = url.indexOf('?')
        if (q < 0) return url
        val base = url.substring(0, q)
        val kept = url.substring(q + 1).split("&")
            .filter { it.isNotBlank() && !it.startsWith("stp=") }
        return base + "?" + (listOf("stp=dst-jpg_e35_tt6") + kept).joinToString("&")
    }

    /** 音频轨判定：IG 的 DASH 音频走 `/m78/`，或 `efg` 里带 `audio`/`heaac` */
    /** 统一成「无跟踪参数」的帖子地址：https://www.instagram.com/{p|reel|tv}/{shortcode}/ */
    private fun canonicalUrl(link: DetectedVideoLink): String {
        val kind = when (link.kind.lowercase()) {
            "reel", "reels" -> "reel"
            "tv" -> "tv"
            else -> "p"
        }
        return "https://www.instagram.com/" + kind + "/" + link.id + "/"
    }

    /** 打开一个页面并跑收集脚本，返回页面回传的 JSON；拿不到返回 null */
    private suspend fun collect(url: String): JSONObject? {
        val json = HeadlessWebView.loadAndExtract(
            url = url,
            userAgent = VideoHttp.UA_CHROME,
            readyCheckJs = "window.__yunxIgDone===true",
            extractJs = "window.__yunxIgPayload||''",
            timeoutMs = 35_000L,
            extraDocumentStartJs = listOf(COLLECT_JS)
        ) ?: return null
        return runCatching { JSONObject(json) }.getOrNull()
    }

    /** embed 页只有视频轨（m86）、没有音频轨（m78）时，需要再抓一次主站页补齐声音 */
    private fun needsMainPage(obj: JSONObject): Boolean {
        val prog = obj.optJSONArray("prog")?.length() ?: 0
        if (prog > 0) return false
        val mp4 = obj.optJSONArray("mp4")?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf(String::isNotBlank) }
        }.orEmpty()
        if (mp4.any { isAudioTrack(it) }) return false
        val hasVideo = mp4.isNotEmpty() || obj.optString("video").startsWith("http")
        return hasVideo
    }

    /** 从 payload 的 media[] 里取每张图的三档候选（hd → srcset 最大 → 页面地址） */
    private fun mediaCandidates(o: JSONObject?): List<List<String>> {
        val arr = o?.optJSONArray("media") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val m = arr.optJSONObject(i) ?: return@mapNotNull null
            listOf(m.optString("hd"), m.optString("s"), m.optString("u"))
                .filter { it.startsWith("http") }
                .distinct()
                .takeIf { it.isNotEmpty() }
        }
    }

    /**
     * 逐档校验可访问性：IG 的 CDN 地址带签名（oh/oe），偶尔会 403/过期；
     * 用 Range: bytes=0-0 探一下（几乎不耗流量），第一个 2xx 的就是要用的地址。
     * 全部失败时退回第一档（hd），交给下载器报错。
     */
    private suspend fun resolveImages(candidates: List<List<String>>): List<String> {
        if (candidates.isEmpty()) return emptyList()
        return candidates.map { list ->
            var chosen = list.first()
            for (u in list) {
                val ok = runCatching {
                    val r = VideoHttp.request(u, headers = mediaHeaders + mapOf("Range" to "bytes=0-0"))
                    r.status in 200..299 || r.status == 206
                }.getOrDefault(false)
                if (ok) { chosen = u; break }
            }
            chosen
        }.distinct()
    }

    /** 一页里拿到的媒体数量（图片 + 视频 + 分轨），用来在「主站」和「embed」之间挑内容更全的那次 */
    private fun mediaCount(obj: JSONObject?): Int {
        if (obj == null) return 0
        val imgs = obj.optJSONArray("imgs")?.length() ?: 0
        val prog = obj.optJSONArray("prog")?.length() ?: 0
        val mp4 = obj.optJSONArray("mp4")?.length() ?: 0
        val direct = if (obj.optString("video").isNotBlank()) 1 else 0
        return imgs + prog + mp4 + direct
    }

    internal fun isAudioTrack(url: String): Boolean =
        url.contains("/m78/") || url.contains("heaac_audio") || url.contains("dash_ln_heaac")

    // ---------------------------------------------------------------- 元数据（纯函数，可单测）

    /** `og:title` 形如 `Instagram 用户 张三 : "文案…"` 或 `Instagram user X : "..."` → 文案 */
    internal fun captionOf(ogTitle: String): String {
        val afterColon = ogTitle.substringAfter("\"", "").substringBeforeLast("\"", "")
        if (afterColon.isNotBlank()) return afterColon.trim()
        val idx = ogTitle.indexOf(':')
        return if (idx >= 0) ogTitle.substring(idx + 1).trim().trim('"') else ogTitle.trim()
    }

    /** 从 `og:title` 取作者昵称：`Instagram 用户 <昵称> : "..."` 里 `<昵称>` 那段 */
    internal fun authorOf(ogTitle: String): String {
        val before = ogTitle.substringBefore("\"", ogTitle).substringBeforeLast(':').trim()
        // 注意：不能把两次 substringAfter 串起来 —— 第二个找不到 "user " 时会把前一个结果覆盖回 before
        val zh = before.substringAfter("用户 ", before)
        val name = if (zh != before) zh else before.substringAfter("user ", before)
        return name.trim()
    }

    /** 从 `og:description` 取用户名：`… - <username>，<日期> : "..."` */
    internal fun authorIdOf(ogDesc: String): String =
        Regex("""-\s*([A-Za-z0-9._]+?)\s*[,，]""").find(ogDesc)?.groupValues?.getOrNull(1).orEmpty()

    /** 从 `og:description` 取发布时间（英文 `November 13, 2026` 或中文 `2026年11月13日`），失败返回 0 */
    internal fun timestampOf(ogDesc: String): Long {
        Regex("""([A-Z][a-z]{2,8} \d{1,2}, \d{4})""").find(ogDesc)?.groupValues?.getOrNull(1)?.let { text ->
            val fmt = SimpleDateFormat("MMMM d, yyyy", Locale.ENGLISH)
            runCatching { fmt.parse(text)?.time?.div(1000L) }.getOrNull()?.let { return it }
        }
        Regex("""(\d{4})年(\d{1,2})月(\d{1,2})日""").find(ogDesc)?.let { m ->
            val fmt = SimpleDateFormat("yyyy-M-d", Locale.US)
            runCatching { fmt.parse("${m.groupValues[1]}-${m.groupValues[2]}-${m.groupValues[3]}")?.time?.div(1000L) }
                .getOrNull()?.let { return it }
        }
        return 0L
    }

    // ---------------------------------------------------------------- 页面内收集脚本

    /**
     * 在页面文档开始时就挂上，等页面渲染后：
     * 1. 记录所有 `naturalWidth>=1000` 的大图（轮播会新增）；
     * 2. 先关掉登录弹窗（它挡住 Next），再按 0.8–1.2s 间隔逐张翻（最多 24 次），连续 3 次没有新图就收工；
     * 3. 从 `performance` 里收 `.mp4` 请求地址（含 DASH 分轨）；
     * 4. 命中登录墙/频繁提示时提前收工并带上错误码。
     */
    /** 读取「当前登录用户名」：从导航栏头像 alt 里取，完成后置 done 标记 */
    private val USER_JS = """
(function(){
  window.__yunxIgUser=""; window.__yunxIgUserDone=false;
  var t0=Date.now();
  function pick(){
    var alts=[].slice.call(document.querySelectorAll("img[alt]")).map(function(i){return i.alt||"";}),i,m;
    for(i=0;i<alts.length;i++){
      m=/([A-Za-z0-9._]{2,30})(?: 的头像| 的個人檔案| profile picture| profile photo)/.exec(alts[i]);
      if(m)return m[1];
    }
    return "";
  }
  function step(){
    var u=pick();
    if(u){window.__yunxIgUser=u;window.__yunxIgUserDone=true;return;}
    if(Date.now()-t0>15000){window.__yunxIgUserDone=true;return;}
    setTimeout(step,500);
  }
  step();
})();
"""

    private val COLLECT_JS = """
(function(){
  window.__yunxIgPayload=""; window.__yunxIgDone=false;
  var t0=Date.now(), imgs=[], clicks=0, mediaImgs=[];
  function meta(p){var a=[].slice.call(document.querySelectorAll("meta"));for(var i=0;i<a.length;i++){var n=a[i].getAttribute("property")||a[i].getAttribute("name");if(n===p)return a[i].getAttribute("content")||"";}return "";}
  function bodyText(){return (document.body&&document.body.innerText)||"";}
  // 只收「帖子媒体」：IG 的帖子图带 t51.82787-15 段，头像/推荐位是 -19，混进来会多出一堆无关图
  // ★ 把 IG 的缩略图参数换成「原图」参数：去掉 stp 里的 c…a 裁切 与 sWxH 尺寸，只留 dst-jpg_e35。
  //   实测同一条路径：s640x640 方形裁切 → 640px；e35 → 2416x3200、1.1MB（才是原图）。
  function hdUrl(u){
    var i=u.indexOf("?"); if(i<0)return u;
    var base=u.slice(0,i), qs=u.slice(i+1);
    var parts=qs.split("&").filter(function(p){return p&&p.indexOf("stp=")!==0;});
    parts.unshift("stp=dst-jpg_e35_tt6");
    return base+"?"+parts.join("&");
  }
  // srcset 里挑宽度最大的那个候选
  function bestSrcset(im){
    var ss=im.getAttribute&&im.getAttribute("srcset"); if(!ss)return "";
    var best="", bw=-1;
    ss.split(",").forEach(function(item){
      var p=item.trim().split(/\s+/); if(!p[0])return;
      var w=parseInt((p[1]||"").replace("w",""),10); if(isNaN(w))w=0;
      if(w>bw){bw=w;best=p[0];}
    });
    return best;
  }
  function addImgs(){
    var a=[].slice.call(document.querySelectorAll("img")),i,im,u;
    for(i=0;i<a.length;i++){
      im=a[i]; u=im.currentSrc||im.src||"";
      if(!u)continue;
      var w=im.naturalWidth||0;
      if(/t51\.[0-9]+-15\//.test(u)){
        var pcls=String((im.parentElement&&im.parentElement.className)||"");
        var inSlide=/_aagv|EmbeddedMedia/.test(pcls);
        var big=w>=200&&!/HoverCard/.test(pcls);
        if(inSlide||big){
          var dup=false;
          for(var k=0;k<mediaImgs.length;k++){if(mediaImgs[k].u===u){dup=true;break;}}
          if(!dup)mediaImgs.push({u:u,hd:hdUrl(u),s:bestSrcset(im),w:w,h:im.naturalHeight||0});
        }
      }
      else if(w>=800&&imgs.indexOf(u)<0&&u.indexOf("-19/")<0)imgs.push(u);
    }
  }
  function mp4s(){try{var r=[].slice.call(performance.getEntriesByType("resource")),o=[];for(var i=0;i<r.length;i++){var n=r[i].name||"";if(n.indexOf(".mp4")>=0){var u=n.split("&bytestart=")[0];if(o.indexOf(u)<0)o.push(u);}}}catch(e){return [];}return o;}
  // 单文件渐进式 mp4（video_versions，type 101/102/103）：自带音轨，无需合轨，兼容性最好
  function progressive(){
    try{
      var html=document.documentElement.innerHTML;
      var blk=/"video_versions"\s*:\s*\[([\s\S]*?)\]/.exec(html);
      if(!blk) return [];
      var re=/"url":"([^"]+)"/g,o=[],m;
      while((m=re.exec(blk[1]))){
        var u=m[1].replace(/\\\//g,"/").replace(/\\u0026/g,"&").replace(/&amp;/g,"&");
        if(u.indexOf("http")===0&&o.indexOf(u)<0) o.push(u);
      }
      return o;
    }catch(e){ return []; }
  }
  function clickEl(el){try{el.dispatchEvent(new MouseEvent("click",{bubbles:true,cancelable:true,view:window}));}catch(e){try{el.click();}catch(e2){}}}
  // 主站会弹「注册即可查看」登录框，挡住轮播的 Next；embed 页没有弹窗，这里对两者都安全
  function dismissModal(){
    var bt=bodyText();
    if(!/注册 Instagram 即可|登录并继续|Log in and continue|See more from/.test(bt))return;
    var els=[].slice.call(document.querySelectorAll("[aria-label]")),i;
    for(i=0;i<els.length;i++){
      var l=els[i].getAttribute("aria-label")||"";
      if(l==="Close"||l==="关闭"||l==="關閉"||l==="关闭窗口"){clickEl(els[i]);break;}
    }
    var ds=[].slice.call(document.querySelectorAll("div[role=dialog]"));
    for(i=0;i<ds.length;i++){try{ds[i].style.display="none";}catch(e){}}
  }
  function caption(){var c=document.querySelector(".Caption");return c?((c.innerText||"").trim()):"";}
  function finish(err){
    if(window.__yunxIgDone)return; addImgs();
    // embed 页的主图常常在 caption 之后才 load 完：一次拿不到就等一会儿再试（最多两次）
    if(!mediaImgs.length&&!imgs.length){
      window.__yunxIgRetry=(window.__yunxIgRetry||0)+1;
      if(window.__yunxIgRetry<=2&&Date.now()-t0<20000){setTimeout(function(){finish(err);},1200);return;}
    }
    var list=mediaImgs.length?mediaImgs:imgs.map(function(x){return {u:x,hd:x,s:"",w:0,h:0};});
    var vids=[],v=[].slice.call(document.querySelectorAll("video")),direct="";
    for(var i=0;i<v.length;i++){
      var src=v[i].currentSrc||v[i].src||"";
      vids.push({d:v[i].duration||0,w:v[i].videoWidth||0,h:v[i].videoHeight||0});
      if(!direct&&/^https?:/.test(src))direct=src;
    }
    window.__yunxIgPayload=JSON.stringify({error:err||"",ogTitle:meta("og:title"),ogDesc:meta("og:description"),ogImage:meta("og:image"),imgs:list.map(function(x){return x.u;}),media:list,mp4:mp4s(),prog:progressive(),vids:vids,video:direct,cap:caption(),url:location.href});
    window.__yunxIgDone=true;
  }
  function step(){
    if(Date.now()-t0>24000){finish("");return;}
    var bt=bodyText();
    if(/Please wait a few minutes|请稍后再试|操作过于频繁/.test(bt)){finish("RATE_LIMITED");return;}
    if(/链接可能已损坏|帖子可能已被移除|may have been removed|isn.t available/.test(bt)){finish("REMOVED");return;}
    dismissModal();
    addImgs();
    if(!meta("og:title")&&!caption()&&mediaImgs.length===0&&imgs.length===0&&!document.querySelector("video")){setTimeout(step,450);return;}
    var all=[].slice.call(document.querySelectorAll("button,[role=button],[aria-label]")),btn=null,i;
    for(i=0;i<all.length;i++){var l=all[i].getAttribute("aria-label")||"";if(l==="下一步"||l==="Next"||l==="下一個"){btn=all[i];break;}}
    var stalled=window.__yunxIgStall||0;
    if(btn&&clicks<30){
      var prev=mediaImgs.length+imgs.length; clicks++; clickEl(btn);
      setTimeout(function(){
        addImgs();
        window.__yunxIgStall=((mediaImgs.length+imgs.length)>prev)?0:(stalled+1);
        if(window.__yunxIgStall>=4){finish("");}else{step();}
      },780+Math.random()*420);
      return;
    }
    setTimeout(function(){finish("");},900);
  }
  function boot(){setTimeout(step,600);}
  if(document.readyState==="loading")document.addEventListener("DOMContentLoaded",boot);else boot();
})();
""".trimIndent()
}
