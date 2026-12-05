package io.legado.app.ui.widget.dialog

import android.content.Context
import android.graphics.drawable.Drawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ImageSpan
import android.util.LruCache
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.bumptech.glide.Glide
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.load.model.GlideUrl
import com.bumptech.glide.load.model.LazyHeaders
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import io.legado.app.R
import io.legado.app.base.adapter.ItemViewHolder
import io.legado.app.base.adapter.RecyclerAdapter
import io.legado.app.constant.AppConst
import io.legado.app.databinding.ItemParagraphCommentBinding
import io.legado.app.databinding.ItemParagraphReplyBinding
import io.legado.app.help.glide.ImageLoader
import io.legado.app.lib.theme.ThemeStore
import io.legado.app.ui.widget.image.CommentImageView
import io.legado.app.utils.dpToPx
import io.legado.app.utils.gone
import io.legado.app.utils.visible
import java.util.Date

/**
 * 段评列表适配器：展示头像 / 昵称 / 等级 / 地区 / 时间 / 内容 / 赞踩 / 楼层，
 * 并支持展开/收起某条评论的回复列表。
 */
class ParagraphCommentAdapter(context: Context) :
    RecyclerAdapter<ParagraphCommentItem, ItemParagraphCommentBinding>(context) {

    interface ReplyListener {
        fun onToggleReplies(item: ParagraphCommentItem)
    }

    interface AudioListener {
        /** 点击语音条：请求 audio 接口补全音频地址并播放/停止 */
        fun onToggleAudio(item: ParagraphCommentItem)
    }

    interface ImageListener {
        /** 点击评论/回复图片：打开大图查看 */
        fun onImageClick(url: String)
    }

    /** 已解码图片的宽高比缓存（url -> w/h），列表复用与重新绑定时避免尺寸跳变 */
    private val imageRatioCache = object : LruCache<String, Float>(64) {
        override fun sizeOf(key: String, value: Float): Int = 1
    }

    var replyListener: ReplyListener? = null
    var audioListener: AudioListener? = null
    var imageListener: ImageListener? = null

    /** 列表每次真正更新（含 DiffUtil 异步重排完成）后回调，供弹窗在末尾处自动继续加载下一页 */
    var onListChanged: (() -> Unit)? = null

    override fun getViewBinding(parent: ViewGroup): ItemParagraphCommentBinding {
        return ItemParagraphCommentBinding.inflate(inflater, parent, false)
    }

    override fun onCurrentListChanged() {
        // 同步调用，弹窗内部会再 post 一次，保证发生在本次数据提交完成、hasMore/页码更新之后
        onListChanged?.invoke()
    }

    override fun convert(
        holder: ItemViewHolder,
        binding: ItemParagraphCommentBinding,
        item: ParagraphCommentItem,
        payloads: MutableList<Any>
    ) {
        binding.apply {
            ImageLoader.load(context, item.avatar)
                .placeholder(R.drawable.image_cover_default)
                .error(R.drawable.image_cover_default)
                .circleCrop()
                .into(ivAvatar)

            tvNickname.text = item.nickname.ifBlank {
                context.getString(R.string.paragraph_comment_anonymous)
            }

            // 神评论角标（起点 EssenceType==2 / IsEssence==true）
            if (item.isGod) {
                tvGod.visible()
            } else {
                tvGod.gone()
            }

            if (item.level.isBlank()) {
                tvLevel.gone()
            } else {
                tvLevel.text = item.level
                tvLevel.visible()
            }
            if (item.ip.isBlank()) {
                tvIp.gone()
            } else {
                tvIp.text = item.ip
                tvIp.visible()
            }
            tvTime.text = formatTime(item.time)

            if (item.floor > 0) {
                tvFloor.text = context.getString(R.string.paragraph_comment_floor, item.floor)
                tvFloor.visible()
            } else {
                tvFloor.gone()
            }

            // 正文为空时不再用"图片评论/语音评论"占位：媒体本身已表达内容，
            // 占位文字会与下方的语音胶囊重复，显得冗余
            if (item.content.isNotBlank()) {
                tvContent.text = formatContent(context, item.content)
                tvContent.visible()
            } else {
                tvContent.text = ""
                tvContent.gone()
            }
            bindImages(binding.llImages, binding.ivImg1, binding.ivImg2, binding.ivImg3, item.images)
            bindAudio(binding.tvAudio, item)

            if (item.agree > 0) {
                tvAgree.text = "♡ ${item.agree}"
                tvAgree.visible()
            } else {
                tvAgree.gone()
            }
            if (item.oppose > 0) {
                tvDislike.text = context.getString(R.string.paragraph_comment_dislike, item.oppose)
                tvDislike.visible()
            } else {
                tvDislike.gone()
            }

            setupReplyButton(binding, item)
            bindReplies(binding, item)
        }
    }

    /** 回复按钮状态：未加载->展开 N 条回复；加载中->加载中…；已加载->收起/无回复隐藏 */
    private fun setupReplyButton(binding: ItemParagraphCommentBinding, item: ParagraphCommentItem) {
        val btn = binding.tvReplyBtn
        when {
            item.repliesLoading -> {
                btn.text = context.getString(R.string.paragraph_comment_loading)
                btn.visible()
                btn.isEnabled = false
            }

            item.repliesLoaded -> {
                if (item.replies.isEmpty()) {
                    btn.gone()
                } else {
                    btn.text = context.getString(R.string.paragraph_comment_collapse_replies)
                    btn.visible()
                    btn.isEnabled = true
                }
            }

            else -> {
                // 无评论 ID（如番茄主楼无 Id 字段）时只能展开评论自带的内嵌回复，
                // 按钮条数以实际内嵌条数为准，避免"展开 N 条"却只显示预览里的几条
                val showCount = if (item.id.isBlank()) item.replies.size else item.replyCount
                when {
                    showCount > 0 -> {
                        btn.text = context.getString(
                            R.string.paragraph_comment_expand_replies,
                            showCount
                        )
                        btn.visible()
                        btn.isEnabled = true
                    }

                    // 语音/图片段评的回复计数常为 0（接口只给 ReviewCount，真实值在
                    // RootReviewReplyCount），这里仍留一个入口，点开由接口判定有无回复
                    item.id.isNotBlank() && (item.audio.isNotBlank() || item.images.isNotEmpty()) -> {
                        btn.text = context.getString(R.string.paragraph_comment_view_replies)
                        btn.visible()
                        btn.isEnabled = true
                    }

                    else -> btn.gone()
                }
            }
        }
    }

    /** 展开/收起回复列表 */
    private fun bindReplies(binding: ItemParagraphCommentBinding, item: ParagraphCommentItem) {
        val container = binding.replyContainer
        container.removeAllViews()
        if (item.repliesLoaded) {
            container.visible()
            item.replies.forEach { reply ->
                val replyBinding = ItemParagraphReplyBinding.inflate(inflater, container, false)
                replyBinding.apply {
                    ImageLoader.load(context, reply.avatar)
                        .placeholder(R.drawable.image_cover_default)
                        .error(R.drawable.image_cover_default)
                        .circleCrop()
                        .into(ivAvatar)
                    tvNickname.text = reply.nickname.ifBlank {
                        context.getString(R.string.paragraph_comment_anonymous)
                    }
                    if (reply.replyTo.isBlank()) {
                        tvReplyTo.gone()
                    } else {
                        tvReplyTo.text = context.getString(
                            R.string.paragraph_comment_reply_to,
                            reply.replyTo
                        )
                        tvReplyTo.visible()
                    }
                    if (reply.content.isNotBlank()) {
                        tvContent.text = formatContent(context, reply.content)
                        tvContent.visible()
                    } else {
                        tvContent.text = ""
                        tvContent.gone()
                    }
                    bindImages(
                        replyBinding.llImages, replyBinding.ivImg1, replyBinding.ivImg2,
                        replyBinding.ivImg3, reply.images, REPLY_IMAGE_MAX_HEIGHT_DP
                    )
                    bindAudio(replyBinding.tvAudio, reply.audio)
                    tvTime.text = formatTime(reply.time)
                    if (reply.agree > 0) {
                        tvAgree.text = context.getString(
                            R.string.paragraph_comment_like,
                            reply.agree
                        )
                        tvAgree.visible()
                    } else {
                        tvAgree.gone()
                    }
                }
                container.addView(replyBinding.root)
            }
        } else {
            container.gone()
        }
    }

    override fun registerListener(holder: ItemViewHolder, binding: ItemParagraphCommentBinding) {
        binding.tvReplyBtn.setOnClickListener {
            getItem(holder.layoutPosition)?.let { item ->
                replyListener?.onToggleReplies(item)
            }
        }
    }

    /**
     * 绑定评论/回复图片：最多 3 张，超过则只显示前 3 张；点击图片打开大图。
     *
     * 单图按原图比例自适应高度，多图固定正方形网格，
     * 避免原先统一 112dp 高度把横图压成一条、竖图裁掉大半。
     */
    private fun bindImages(
        container: LinearLayout,
        img1: CommentImageView,
        img2: CommentImageView,
        img3: CommentImageView,
        images: List<String>,
        maxHeightDp: Int = COMMENT_IMAGE_MAX_HEIGHT_DP
    ) {
        val list = images.take(3)
        if (list.isEmpty()) {
            container.gone()
            return
        }
        container.visible()
        val views = listOf(img1, img2, img3)
        val single = list.size == 1
        views.forEachIndexed { index, view ->
            if (index >= list.size) {
                view.gone()
                return@forEachIndexed
            }
            view.visible()
            val lp = (view.layoutParams as? LinearLayout.LayoutParams)
                ?: LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            if (single) {
                // 单图：宽度交给控件按比例计算（wrap_content + 父级可用宽度上限）
                view.mode = CommentImageView.Mode.SINGLE
                view.setMaxHeightDp(maxHeightDp)
                val cachedRatio = imageRatioCache.get(list[index])
                if (cachedRatio != null) {
                    view.setAspectRatio(cachedRatio)
                } else {
                    view.resetAspectRatio()
                }
                lp.width = ViewGroup.LayoutParams.WRAP_CONTENT
                lp.weight = 0f
            } else {
                // 多图：等分列宽，控件内部按正方形测量
                view.mode = CommentImageView.Mode.GRID
                lp.width = 0
                lp.weight = 1f
            }
            view.layoutParams = lp
            loadCommentImage(view, list[index])
        }
    }

    private fun loadCommentImage(view: CommentImageView, url: String) {
        Glide.with(context)
            .load(buildQidianImageModel(url))
            .placeholder(R.drawable.bg_comment_image_placeholder)
            .error(R.drawable.bg_comment_image_placeholder)
            .listener(object : RequestListener<Drawable> {
                override fun onLoadFailed(
                    e: GlideException?,
                    model: Any?,
                    target: Target<Drawable>,
                    isFirstResource: Boolean
                ): Boolean = false

                override fun onResourceReady(
                    resource: Drawable,
                    model: Any,
                    target: Target<Drawable>?,
                    dataSource: DataSource,
                    isFirstResource: Boolean
                ): Boolean {
                    val width = resource.intrinsicWidth
                    val height = resource.intrinsicHeight
                    if (width > 0 && height > 0) {
                        val ratio = width.toFloat() / height
                        imageRatioCache.put(url, ratio)
                        view.setAspectRatio(ratio)
                    }
                    return false
                }
            })
            .into(view)
        view.setOnClickListener {
            if (url.isNotBlank()) imageListener?.onImageClick(url)
        }
    }

    /**
     * 起点配图统一规范化并补齐 CDN 请求头。
     * 网页端同源加载正常，但 Android 直接请求 CDN 时可能因缺少 Referer/User-Agent 被拒绝。
     * 同时兼容 //、http、HTML 实体、反斜杠转义和多层 URL 编码。
     */
    private fun buildQidianImageModel(raw: String): Any {
        var url = raw.trim()
        repeat(2) {
            url = runCatching { java.net.URLDecoder.decode(url, "UTF-8") }.getOrDefault(url)
        }
        url = url
            .replace("\\\\/", "/")
            .replace("&amp;", "&", ignoreCase = true)
            .replace("&quot;", "\"", ignoreCase = true)
            .trim()
        if (url.startsWith("//")) url = "https:$url"
        if (url.startsWith("http://", ignoreCase = true)) {
            url = "https://" + url.substring(7)
        }
        if (!url.startsWith("https://", ignoreCase = true)) return url

        val headers = LazyHeaders.Builder()
            .addHeader("User-Agent", "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 Chrome/140.0 Mobile Safari/537.36")
            .addHeader("Referer", "https://www.qidian.com/")
            .build()
        return GlideUrl(url, headers)
    }

    /** 绑定语音评论条：可点击，根据加载/播放状态切换文案 */
    private fun bindAudio(tvAudio: TextView, item: ParagraphCommentItem) {
        if (item.audio.isBlank()) {
            tvAudio.gone()
            return
        }
        tvAudio.visible()
        tvAudio.text = when {
            item.audioLoading -> context.getString(R.string.paragraph_comment_loading)
            item.audioPlaying -> context.getString(R.string.paragraph_comment_playing)
            else -> context.getString(R.string.paragraph_comment_voice)
        }
        applyAudioIcon(tvAudio)
        tvAudio.setOnClickListener { audioListener?.onToggleAudio(item) }
    }

    /** 绑定回复语音标记（无播放能力，仅提示） */
    private fun bindAudio(tvAudio: TextView, audio: String) {
        if (audio.isBlank()) {
            tvAudio.gone()
        } else {
            tvAudio.text = context.getString(R.string.paragraph_comment_voice)
            applyAudioIcon(tvAudio)
            tvAudio.visible()
        }
    }

    /** 语音胶囊左侧的小播放三角：固定 11dp，避免矢量图按 24dp 撑高控件 */
    private fun applyAudioIcon(tv: TextView) {
        val size = 11.dpToPx()
        val icon = ContextCompat.getDrawable(tv.context, R.drawable.ic_play_24dp)?.mutate() ?: return
        icon.setBounds(0, 0, size, size)
        icon.setTint(ThemeStore.accentColor(tv.context))
        tv.setCompoundDrawables(icon, null, null, null)
        tv.compoundDrawablePadding = 5.dpToPx()
    }

    companion object {
        /** 单图最大高度：在弹窗内留出正文空间，超过则等比缩小 */
        private const val COMMENT_IMAGE_MAX_HEIGHT_DP = 260
        private const val REPLY_IMAGE_MAX_HEIGHT_DP = 180

        /** 起点段评表情码映射（与镜像站前端 qd.html 的 commentEmojiMap 一致） */
        private val COMMENT_EMOJI_MAP: Map<Int, String> = mapOf(
            1 to "👏", 2 to "🌹", 3 to "🤝", 4 to "😁", 5 to "😄", 6 to "🥺", 7 to "🙂", 8 to "😏",
            9 to "😙", 10 to "👆🏻🐽", 11 to "🙄", 12 to "😭", 13 to "😵", 14 to "😥", 15 to "🖕🏻", 16 to "🥵",
            17 to "😓", 18 to "🤫", 19 to "😂", 20 to "😢", 21 to "😍", 22 to "🤕🔨", 23 to "😑", 24 to "😫",
            25 to "🤗", 26 to "🤪", 27 to "🙏", 28 to "😣", 29 to "💪", 30 to "💀", 31 to "😳", 32 to "😎",
            33 to "🤭", 34 to "😄👏", 35 to "👍🏻", 36 to "🤓", 37 to "😡", 38 to "🙁", 39 to "😄❓", 40 to "😞",
            41 to "😧", 42 to "💋", 43 to "☺️", 44 to "🤬", 45 to "😴", 46 to "🤠🚬", 47 to "😱", 48 to "🐷",
            49 to "😪", 50 to "🤐", 51 to "🥴", 52 to "🌙", 53 to "❤️", 54 to "🔪", 55 to "🎁", 56 to "💔",
            57 to "👊🏻", 58 to "😒", 59 to "✌🏻️", 60 to "😮", 61 to "🤨", 62 to "😴", 63 to "👏🏻", 64 to "🐲"
        )

        /** 段评内容里的表情码标记，如 `[fn=12]` / `*[fn＝12]` */
        private val FN_EMOJI_REGEX = Regex("""\*?\[fn[=＝](\d+)\]""")

        /** 内联表情图片的占位字符（对象替换符，用于承载 ImageSpan） */
        private val EMOJI_PLACEHOLDER = '\uFFFC'

        /** 匹配所有方括号表情标记：起点 `*[fn=N]` / `[fn=N]` 与番茄 `[中文名]` */
        private val EMOJI_TOKEN_REGEX = Regex("""\*?\[fn[=＝]\d+\]|\[[^\[\]]+\]""")

        /** 番茄/中文段评占位符 → Unicode 表情。番茄评论的表情是 `[名称]` 占位符，
         *  站点前端由后端 emojiEndpoint 映射为图片，原生端用 Unicode emoji 兜底展示。 */
        private val FQ_EMOJI_MAP: Map<String, String> = mapOf(
            // 笑 / 开心
            "[笑哭]" to "😂", "[大笑]" to "😄", "[笑]" to "😄", "[哈哈]" to "😃", "[嘻嘻]" to "😁", "[憨笑]" to "😊",
            "[微笑]" to "🙂", "[呲牙]" to "😁", "[开心]" to "😄", "[高兴]" to "😀", "[得意]" to "😏",
            "[坏笑]" to "😏", "[奸笑]" to "😏", "[偷笑]" to "😏", "[阴险]" to "😏", "[滑稽]" to "🤪",
            "[调皮]" to "😜", "[吐舌]" to "😛", "[哇]" to "😮", "[期待]" to "🥰",
            // 喜欢 / 害羞
            "[色]" to "😍", "[花痴]" to "😍", "[可爱]" to "🥰", "[害羞]" to "😳", "[脸红]" to "😳",
            "[眨眼]" to "😉", "[飞吻]" to "😘", "[亲亲]" to "😗", "[送心]" to "😘",
            // 哭 / 难过
            "[大哭]" to "😭", "[流泪]" to "😢", "[哭]" to "😭", "[哭泣]" to "😢", "[委屈]" to "🥺", "[可怜]" to "🥺",
            "[难过]" to "😔", "[失望]" to "😞", "[伤心]" to "😢", "[不开心]" to "😞",
            // 生气
            "[生气]" to "😡", "[发怒]" to "😡", "[愤怒]" to "😡", "[抓狂]" to "🤬", "[怄火]" to "😤",
            "[哼]" to "😤", "[不服]" to "😤",
            // 惊讶 / 恐惧
            "[惊讶]" to "😲", "[惊呆]" to "😲", "[震惊]" to "😱", "[惊恐]" to "😱", "[吓]" to "😱",
            "[恐惧]" to "😨", "[吃惊]" to "😮",
            // 无语 / 鄙视 / 思考
            "[无语]" to "😒", "[白眼]" to "🙄", "[翻白眼]" to "🙄", "[鄙视]" to "😒", "[嫌弃]" to "🙄",
            "[傲慢]" to "😏", "[抠鼻]" to "🤨", "[疑惑]" to "🤔", "[疑问]" to "🤔", "[思考]" to "🤔", "[嘘]" to "🤫",
            // 尴尬 / 汗
            "[尴尬]" to "😅", "[汗]" to "😓", "[流汗]" to "😓", "[擦汗]" to "😅", "[冷汗]" to "😰", "[天啊]" to "😱",
            // 困 / 累 / 晕
            "[困]" to "😴", "[睡觉]" to "😴", "[哈欠]" to "🥱", "[发呆]" to "😶", "[晕]" to "😵",
            // 手势 / 动作
            "[强]" to "👍", "[赞]" to "👍", "[good]" to "👍", "[弱]" to "👎", "[加油]" to "💪", "[奋斗]" to "💪",
            "[抱拳]" to "🙏", "[握手]" to "🤝", "[胜利]" to "✌️", "[耶]" to "✌️", "[拳头]" to "👊", "[鼓掌]" to "👏",
            "[拜拜]" to "👋", "[打call]" to "🙌", "[OK]" to "👌", "[666]" to "6️⃣", "[比心]" to "🫶",
            "[收到]" to "👍", "[好的]" to "👍", "[狗头]" to "🐶", "[吃瓜]" to "🍉",
            // 物品 / 符号
            "[爱心]" to "❤️", "[心]" to "❤️", "[心碎]" to "💔", "[玫瑰]" to "🌹", "[鲜花]" to "🌸",
            "[礼物]" to "🎁", "[蛋糕]" to "🎂", "[啤酒]" to "🍺", "[咖啡]" to "☕", "[西瓜]" to "🍉",
            "[月亮]" to "🌙", "[太阳]" to "☀️", "[星星]" to "⭐", "[便便]" to "💩", "[骷髅]" to "💀",
            "[炸弹]" to "💣", "[闪电]" to "⚡", "[烟花]" to "🎆", "[爆竹]" to "🧨", "[干杯]" to "🍻",
            // 补充（陆续反馈补充）
            "[什么]" to "🤔", "[尬笑]" to "😅", "[撇嘴]" to "😒", "[做鬼脸]" to "😜", "[酷]" to "😎",
            "[快哭了]" to "😭", "[舔屏]" to "😋", "[怒]" to "😡", "[捂脸]" to "🤦", "[吐]" to "🤮",
            "[敬礼]" to "🫡", "[石化]" to "🗿", "[KISS]" to "😘", "[懂了]" to "👌", "[探究]" to "🔍",
            "[重拳出击]" to "👊", "[盯]" to "👀", "[你细品]" to "🤔", "[赶稿中]" to "✍️", "[注意]" to "⚠️",
            "[饱了]" to "😋", "[码住]" to "📌", "[学会了]" to "🎓", "[顶帖]" to "⬆️", "[求爆更]" to "🙏",
            "[求关注]" to "🙏", "[我也强推]" to "💪", "[雀食神作]" to "🌟", "[已种草]" to "🌱", "[书架加一]" to "📚"
        )

        /** 番茄官方 53 个段评表情：占位符 -> 本地 drawable 资源。
         *  资源图片来自番茄小说 App 内置的官方段评表情（emoji_config 序号 1~53），
         *  原图为 120x120 webp，存放于 drawable-nodpi/fq_emoji_*.webp。 */
        private val FQ_EMOJI_IMAGE_MAP: Map<String, Int> = mapOf(
            "[微笑]" to R.drawable.fq_emoji_1, "[偷笑]" to R.drawable.fq_emoji_2, "[笑]" to R.drawable.fq_emoji_3,
            "[什么]" to R.drawable.fq_emoji_4, "[害羞]" to R.drawable.fq_emoji_5, "[爱慕]" to R.drawable.fq_emoji_6,
            "[飞吻]" to R.drawable.fq_emoji_7, "[奸笑]" to R.drawable.fq_emoji_8, "[尬笑]" to R.drawable.fq_emoji_9,
            "[思考]" to R.drawable.fq_emoji_10, "[撇嘴]" to R.drawable.fq_emoji_11, "[做鬼脸]" to R.drawable.fq_emoji_12,
            "[酷]" to R.drawable.fq_emoji_13, "[翻白眼]" to R.drawable.fq_emoji_14, "[惊呆]" to R.drawable.fq_emoji_15,
            "[震惊]" to R.drawable.fq_emoji_16, "[送心]" to R.drawable.fq_emoji_17, "[委屈]" to R.drawable.fq_emoji_18,
            "[快哭了]" to R.drawable.fq_emoji_19, "[笑哭]" to R.drawable.fq_emoji_20, "[哭]" to R.drawable.fq_emoji_21,
            "[大笑]" to R.drawable.fq_emoji_22, "[舔屏]" to R.drawable.fq_emoji_23, "[怒]" to R.drawable.fq_emoji_24,
            "[捂脸]" to R.drawable.fq_emoji_25, "[吐]" to R.drawable.fq_emoji_26, "[恐惧]" to R.drawable.fq_emoji_27,
            "[抓狂]" to R.drawable.fq_emoji_28, "[敬礼]" to R.drawable.fq_emoji_29, "[石化]" to R.drawable.fq_emoji_30,
            "[OK]" to R.drawable.fq_emoji_31, "[赞]" to R.drawable.fq_emoji_32, "[爱心]" to R.drawable.fq_emoji_33,
            "[伤心]" to R.drawable.fq_emoji_34, "[KISS]" to R.drawable.fq_emoji_35, "[懂了]" to R.drawable.fq_emoji_36,
            "[探究]" to R.drawable.fq_emoji_37, "[重拳出击]" to R.drawable.fq_emoji_38, "[吃瓜]" to R.drawable.fq_emoji_39,
            "[盯]" to R.drawable.fq_emoji_40, "[你细品]" to R.drawable.fq_emoji_41, "[赶稿中]" to R.drawable.fq_emoji_42,
            "[注意]" to R.drawable.fq_emoji_43, "[饱了]" to R.drawable.fq_emoji_44, "[码住]" to R.drawable.fq_emoji_45,
            "[学会了]" to R.drawable.fq_emoji_46, "[顶帖]" to R.drawable.fq_emoji_47, "[求爆更]" to R.drawable.fq_emoji_48,
            "[求关注]" to R.drawable.fq_emoji_49, "[我也强推]" to R.drawable.fq_emoji_50, "[雀食神作]" to R.drawable.fq_emoji_51,
            "[已种草]" to R.drawable.fq_emoji_52, "[书架加一]" to R.drawable.fq_emoji_53
        )

        /** 内联表情图片的显示尺寸（dp），约等于文字高度 */
        private const val FQ_EMOJI_SIZE_DP = 18

        /**
         * 将段评内容渲染为带官方表情图片的富文本（Spannable）：
         * 1. 番茄 `[中文名]` 占位符 -> 本地官方表情图片（ImageSpan）
         * 2. 起点 `[fn=N]` 表情码 -> Unicode emoji 兜底
         * 3. 其余未知占位符保留原文
         */
        fun formatContent(context: Context, text: String): CharSequence {
            if (text.isBlank()) return text
            val sb = SpannableStringBuilder()
            val emojiSize = FQ_EMOJI_SIZE_DP.dpToPx()
            var last = 0
            EMOJI_TOKEN_REGEX.findAll(text).forEach { m ->
                sb.append(text, last, m.range.first)
                val token = m.value
                val fnCode = FN_EMOJI_REGEX.matchEntire(token)
                if (fnCode != null) {
                    // 起点 `[fn=N]` / `*[fn=N]`：Unicode emoji 兜底
                    val code = fnCode.groupValues[1].toIntOrNull()
                    sb.append(code?.let { COMMENT_EMOJI_MAP[it] } ?: token)
                } else {
                    val resId = FQ_EMOJI_IMAGE_MAP[token]
                    if (resId != null) {
                        val drawable = ContextCompat.getDrawable(context, resId)?.mutate()
                        if (drawable != null) {
                            drawable.setBounds(0, 0, emojiSize, emojiSize)
                            val start = sb.length
                            sb.append(EMOJI_PLACEHOLDER)
                            sb.setSpan(
                                ImageSpan(drawable, ImageSpan.ALIGN_BASELINE),
                                start, start + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                            )
                        } else {
                            sb.append(token)
                        }
                    } else {
                        // 非官方表情占位符：Unicode 兜底，兜底也没有则保留原文
                        sb.append(FQ_EMOJI_MAP[token] ?: token)
                    }
                }
                last = m.range.last + 1
            }
            sb.append(text, last, text.length)
            return sb
        }

        /** 时间戳（毫秒）转可读时间；兼容秒级时间戳 */
        fun formatTime(time: Long): String {
            if (time <= 0) return ""
            val t = if (time < 100_000_000_000L) time * 1000 else time
            return AppConst.dateFormat.format(Date(t))
        }
    }
}
