package com.mytvb.feature.dynamic

import android.view.LayoutInflater
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import android.os.SystemClock
import com.mytvb.R
import com.mytvb.core.common.log.AppLog
import com.mytvb.databinding.CellFollowingBinding
import com.mytvb.model.user.FollowingModel
import com.mytvb.core.ui.focus.FocusAutoSwitch
import com.mytvb.core.ui.image.ImageLoader
import com.mytvb.core.ui.user.UserBadgeText
import com.mytvb.core.ui.user.UserBadgesStore
import java.lang.ref.WeakReference

class DynamicUpAdapter(
    private val onItemClick: (FollowingModel) -> Unit,
    // 长按 OK 打开 UP 主主页（issue#158）；「全部动态」条目（mid=0）无主页不响应
    private val onItemLongClick: ((FollowingModel) -> Unit)? = null,
    private val onItemFocused: (() -> Unit)? = null,
    private val onLeftEdge: () -> Boolean = { false },
    private val onRightEdge: () -> Boolean = { false },
) : RecyclerView.Adapter<DynamicUpAdapter.ViewHolder>() {

    companion object {
        private const val TAG = "DynamicFrag"

        /**
         * 程序化焦点恢复的抑制窗时长。只需覆盖「requestFocus → onFocusChange 回调」的间隙
         * （含 RecyclerViewFocusRestoreHelper 的 scrollToPosition+post 延迟落焦与 48ms 恢复
         * 重试），过短会漏抑制、过长会吃掉用户紧随的手动方向键导航，500ms 折中。
         */
        private const val PROGRAMMATIC_FOCUS_SUPPRESS_WINDOW_MS = 500L
    }

    private val items = ArrayList<FollowingModel>()
    private var selectedPosition = 0
    private var avatarLoadsEnabled = false
    private var autoSwitchToken = 0
    private var pendingAutoSwitchHolder: WeakReference<ViewHolder>? = null

    /** 程序化恢复抑制窗截止时刻（elapsedRealtime），0 表示从未抑制过。 */
    private var programmaticSuppressUntilMs = 0L
    private var programmaticSuppressReason: String? = null

    /**
     * 抑制目标行（恢复预期落点）：null 表示「窗内一次性」，非 null 时窗内只有落到该行
     * 的焦点变化才抑制，落到别的行按用户导航处理，不吞连按。
     */
    private var programmaticSuppressTargetPos: Int? = null

    /**
     * 程序化焦点恢复（进详情页返回/onHiddenChanged/overlay 弹出锚点恢复等由代码发起的
     * requestFocus）落左列表前调用：只抑制恢复那一次落焦的 auto-switch（[targetPos]
     * 为预期落点，null 退化为窗内首次左列表焦点回调即抑制），并作废已排队的陈旧 dwell
     * （token 失效，等效 removeCallbacks——旧任务即使到点也直接 return）。
     * 消费时机见 [consumeProgrammaticSuppress]；用户方向键导航不经过此方法。
     */
    fun beginProgrammaticFocusRestore(reason: String, targetPos: Int?) {
        programmaticSuppressUntilMs =
            SystemClock.elapsedRealtime() + PROGRAMMATIC_FOCUS_SUPPRESS_WINDOW_MS
        programmaticSuppressReason = reason
        programmaticSuppressTargetPos = targetPos
        if (pendingAutoSwitchHolder != null) {
            pendingAutoSwitchHolder = null
            autoSwitchToken++
        }
    }

    private fun activeProgrammaticSuppressReason(): String? =
        programmaticSuppressReason?.takeIf {
            SystemClock.elapsedRealtime() < programmaticSuppressUntilMs
        }

    private fun activeProgrammaticSuppressTargetPos(): Int? =
        programmaticSuppressTargetPos?.takeIf {
            SystemClock.elapsedRealtime() < programmaticSuppressUntilMs
        }

    /**
     * 消费抑制状态：抑制窗内发生任何左列表焦点回调（无论 SUPPRESSED 还是用户已接管
     * 走原逻辑）后立即清除——「只抑制恢复那一次落焦」。避免 requestFocus 未引起焦点
     * 变化时残留，吞掉用户之后的导航。
     */
    private fun consumeProgrammaticSuppress() {
        programmaticSuppressUntilMs = 0L
        programmaticSuppressReason = null
        programmaticSuppressTargetPos = null
    }

    /**
     * UP 列表朝向：横屏是左侧竖列（左右键=跨栏跳转），竖屏是顶部横条（左右键=条内移动）。
     * 由 RecyclerView 实际 LayoutManager 决定，横竖共用同一 Adapter 不额外传参。
     */
    private var horizontalOrientation = false

    init {
        setHasStableIds(true)
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        horizontalOrientation =
            (recyclerView.layoutManager as? LinearLayoutManager)?.orientation == RecyclerView.HORIZONTAL
    }

    fun setData(list: List<FollowingModel>) {
        items.clear()
        items.addAll(list)
        selectedPosition = selectedPosition.coerceIn(0, (list.lastIndex).coerceAtLeast(0))
        notifyDataSetChanged()
    }

    fun getData(): List<FollowingModel> = items.toList()

    fun setSelectedPosition(position: Int) {
        val oldPosition = selectedPosition
        selectedPosition = position
        if (oldPosition in 0 until itemCount) {
            notifyItemChanged(oldPosition)
        }
        if (position in 0 until itemCount) {
            notifyItemChanged(position)
        }
    }

    fun getSelectedPosition(): Int = selectedPosition

    fun setAvatarLoadsEnabled(enabled: Boolean) {
        if (avatarLoadsEnabled == enabled) return
        avatarLoadsEnabled = enabled
        if (itemCount > 0) {
            notifyItemRangeChanged(0, itemCount)
        }
    }

    override fun getItemCount(): Int = items.size

    override fun getItemId(position: Int): Long {
        val item = items.getOrNull(position) ?: return RecyclerView.NO_ID
        return when {
            item.mid > 0L -> item.mid
            item.uname.isNotBlank() -> item.uname.hashCode().toLong()
            else -> position.toLong()
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = CellFollowingBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position], position == selectedPosition)
    }

    override fun onViewRecycled(holder: ViewHolder) {
        super.onViewRecycled(holder)
        if (pendingAutoSwitchHolder?.get() === holder) {
            pendingAutoSwitchHolder = null
            autoSwitchToken++
        }
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        pendingAutoSwitchHolder = null
        autoSwitchToken++
    }

    inner class ViewHolder(
        private val binding: CellFollowingBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        init {
            binding.root.setOnClickListener {
                pendingAutoSwitchHolder = null
                autoSwitchToken++
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) {
                    items.getOrNull(position)?.let(onItemClick)
                }
            }
            binding.root.setOnLongClickListener {
                val position = bindingAdapterPosition
                val up = position.takeIf { it != RecyclerView.NO_POSITION }
                    ?.let { items.getOrNull(it) }
                if (up != null && up.mid > 0L && onItemLongClick != null) {
                    onItemLongClick.invoke(up)
                    true
                } else {
                    // 不消费（含「全部动态」）：长按落空时回退为普通点击筛选
                    false
                }
            }
            binding.root.setOnFocusChangeListener { v, hasFocus ->
                binding.textName.isSelected = hasFocus
                if (hasFocus) {
                    onItemFocused?.invoke()
                    val pos = bindingAdapterPosition
                    val suppressReason = activeProgrammaticSuppressReason()
                    val suppressTargetPos = activeProgrammaticSuppressTargetPos()
                    when (
                        UpAutoSwitchPolicy.decide(
                            enabled = FocusAutoSwitch.enabled(),
                            suppressReason = suppressReason,
                            suppressTargetPos = suppressTargetPos,
                            pos = pos,
                            selectedPosition = selectedPosition
                        )
                    ) {
                        UpAutoSwitchDecision.SUPPRESSED -> AppLog.i(
                            TAG,
                            "up auto-switch suppressed pos=$pos target=$suppressTargetPos reason=$suppressReason"
                        )
                        UpAutoSwitchDecision.SCHEDULED -> {
                            AppLog.i(
                                TAG,
                                "up auto-switch dwell start pos=$pos selected=$selectedPosition"
                            )
                            val token = ++autoSwitchToken
                            pendingAutoSwitchHolder = WeakReference(this)
                            v.postDelayed({
                                if (token != autoSwitchToken) return@postDelayed
                                pendingAutoSwitchHolder = null
                                if (!v.isAttachedToWindow || !v.hasFocus()) return@postDelayed
                                val livePos = bindingAdapterPosition
                                if (livePos == RecyclerView.NO_POSITION || livePos == selectedPosition) {
                                    return@postDelayed
                                }
                                items.getOrNull(livePos)?.let { up ->
                                    AppLog.i(
                                        TAG,
                                        "up auto-switch fire pos=$livePos selected=$selectedPosition upId=${up.mid}"
                                    )
                                    onItemClick(up)
                                }
                            }, FocusAutoSwitch.DWELL_DELAY_MS)
                        }
                        UpAutoSwitchDecision.IDLE -> Unit
                    }
                    // 抑制只作用于恢复那一次落焦：窗内发生过左列表焦点变化即消费
                    if (suppressReason != null) {
                        consumeProgrammaticSuppress()
                    }
                } else {
                    if (pendingAutoSwitchHolder?.get() === this) {
                        pendingAutoSwitchHolder = null
                        autoSwitchToken++
                    }
                }
            }
            binding.root.setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) {
                    return@setOnKeyListener false
                }
                // 竖屏顶部横排：左右键是条内移动，不能交给边缘回调（否则一按右就跳到下方
                // 视频卡片、一按左就跑回底栏，用户实测报的「左右移动焦点跑视频卡片上」）。
                // 条内首/尾消费按键不越界；下键进视频卡片，上键消费（横条已在内容区顶部）。
                if (horizontalOrientation) {
                    return@setOnKeyListener when (keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> bindingAdapterPosition <= 0
                        KeyEvent.KEYCODE_DPAD_RIGHT ->
                            bindingAdapterPosition >= itemCount - 1
                        KeyEvent.KEYCODE_DPAD_DOWN -> onRightEdge()
                        KeyEvent.KEYCODE_DPAD_UP -> true
                        else -> false
                    }
                }
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> onLeftEdge()
                    KeyEvent.KEYCODE_DPAD_RIGHT -> onRightEdge()
                    else -> false
                }
            }
        }

        fun bind(item: FollowingModel, isSelected: Boolean) {
            binding.root.isSelected = isSelected
            // 选中指示竖条已随布局删除（issue#179 方案B：焦点左条由 list_background 承担，selected 仅灰底）
            // 关注接口本身下发 vip（大会员），头像框 pendant 仍只有空间接口才有
            val isVip = item.vip != null && item.vip.vipStatus == 1 && item.vip.vipType > 0
            val displayName = if (item.mid == 0L) {
                binding.root.context.getString(R.string.all_dynamic)
            } else {
                item.uname
            }
            UserBadgeText.bind(binding.textName, displayName, isVip && item.mid != 0L)

            if (item.mid == 0L) {
                ImageLoader.clear(binding.imageAvatar)
                binding.imageAvatar.scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                binding.imageAvatar.setImageResource(R.drawable.ic_dynamic)
                binding.imageAvatar.setBadge(officialVerifyType = -1)
                binding.imageAvatar.tag = 0L
                binding.imageAvatar.setPendant(null)
            } else {
                if (avatarLoadsEnabled || isSelected) {
                    ImageLoader.loadFastAvatar(
                        imageView = binding.imageAvatar,
                        url = item.face,
                        placeholder = R.drawable.default_avatar,
                        error = R.drawable.default_avatar,
                        source = "DynamicUpAdapter.fastAvatar",
                        slot = bindingAdapterPosition,
                        targetCount = 8
                    )
                } else {
                    ImageLoader.clear(binding.imageAvatar)
                    binding.imageAvatar.setImageResource(R.drawable.default_avatar)
                }
                binding.imageAvatar.setBadge(
                    officialVerifyType = item.officialVerify?.type ?: -1,
                    vipStatus = item.vip?.vipStatus ?: 0,
                    vipType = item.vip?.vipType ?: 0,
                    vipAvatarSubscript = item.vip?.avatarSubscript ?: 0
                )
                binding.imageAvatar.tag = item.mid
                binding.imageAvatar.setPendant(null)
                // 头像框仅空间接口下发；只读缓存升级，防列表请求风暴
                UserBadgesStore.enqueue(item.mid, allowFetch = false) { badges ->
                    if (binding.imageAvatar.tag != badges.mid) return@enqueue
                    binding.imageAvatar.setPendant(badges.pendantUrl)
                }
            }
        }


    }
}
