package com.ncell.mod.ui.screens

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import com.ncell.mod.api.AccountApi
import com.ncell.mod.core.NepalTime
import com.ncell.mod.core.firstStr
import com.ncell.mod.core.str
import com.ncell.mod.ui.Anim
import com.ncell.mod.ui.AppNavigator
import com.ncell.mod.ui.FontWeight
import com.ncell.mod.ui.IconType
import com.ncell.mod.ui.MainTab
import com.ncell.mod.ui.RemoteImage
import com.ncell.mod.ui.Screen
import com.ncell.mod.ui.SwipeRefreshView
import com.ncell.mod.ui.SyncStrip
import com.ncell.mod.ui.Theme
import com.ncell.mod.ui.Ui
import org.json.JSONObject
import java.util.Locale

/**
 * Campaign & Play & Win Claimable Rewards screen:
 * - Lists pending rewards from `/v1.0/offermgt/claimable-bonus/list` (cache-first + hairline sync)
 * - Claims rewards via `/v1.0/offermgt/claimable-bonus/claim` with inline button spinner
 * - Collapsible Reward History section showing claimed & expired rewards
 */
class RewardsScreen(
    app: AppNavigator,
    private val onRewardClaimed: (() -> Unit)? = null,
) : Screen(app) {

    private data class BonusItem(
        val claimIdRaw: Any?,
        val claimIdStr: String,
        val status: String,
        val title: String,
        val description: String,
        val value: String,
        val unit: String,
        val iconUrl: String,
        val bgImageUrl: String,
        val claimDeadlineAt: String,
    )

    private lateinit var syncStrip: SyncStrip
    private lateinit var swipeRefresh: SwipeRefreshView
    private lateinit var contentBox: LinearLayout

    private var bonuses: List<BonusItem> = emptyList()
    private var hasData = false
    private var loading = false
    private var claimingId: String? = null
    private var historyExpanded = true

    override fun buildView(): View {
        val root = Ui.vBox(ctx).apply {
            setBackgroundColor(Theme.PAGE_BG)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        root.addView(Ui.topBar(ctx, "My Rewards", onBack = { app.pop() }))
        syncStrip = Ui.syncStrip(ctx)
        root.addView(syncStrip)

        contentBox = Ui.vBox(ctx).apply {
            clipToPadding = false
            val hp = Theme.dp(ctx, 16f)
            setPadding(hp, Theme.dp(ctx, 14f), hp, Theme.dp(ctx, 32f))
        }
        val scroll = ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            addView(contentBox)
        }
        swipeRefresh = SwipeRefreshView(ctx, scroll) {
            loadBonuses(fromSwipe = true)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        root.addView(swipeRefresh)

        loadFromCache()
        return root
    }

    override fun onAppear() {
        loadBonuses(fromSwipe = false)
    }

    private fun loadFromCache() {
        val msisdn = app.store.activeMsisdnHint() ?: return
        val cached = app.store.readCache(msisdn, CACHE_KEY) ?: return
        bonuses = parseBonuses(cached)
        hasData = true
        renderContent()
    }

    private fun loadBonuses(fromSwipe: Boolean) {
        if (loading) {
            if (fromSwipe) swipeRefresh.finishRefresh()
            return
        }
        val msisdn = app.store.activeMsisdnHint()
        loading = true
        if (hasData) {
            syncStrip.setSyncing(true)
        } else {
            renderLoadingState()
        }

        launch(
            work = {
                val resp = app.auth.authenticated { AccountApi.claimableBonuses(it) }
                resp to resp.toString()
            },
            onSuccess = { (resp, encoded) ->
                loading = false
                syncStrip.setSyncing(false)
                if (fromSwipe) swipeRefresh.finishRefresh()
                if (msisdn != null) app.store.writeEncodedCache(msisdn, CACHE_KEY, encoded)
                bonuses = parseBonuses(resp)
                hasData = true
                renderContent()
            },
            onError = { err ->
                loading = false
                syncStrip.setSyncing(false)
                if (fromSwipe) swipeRefresh.finishRefresh()
                if (hasData) {
                    Ui.toast(ctx, err.message ?: "Failed to refresh rewards")
                } else {
                    renderErrorState(err.message ?: "Could not load rewards")
                }
            },
        )
    }

    private fun parseBonuses(resp: JSONObject): List<BonusItem> {
        val arr = AccountApi.extractClaimableBonuses(resp)
        val out = ArrayList<BonusItem>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val rawId = obj.opt("claimId")?.takeUnless { it === JSONObject.NULL }
            val idStr = rawId?.toString()?.trim().orEmpty()
            val status = obj.str("bonusStatus").uppercase(Locale.US)
            val title = obj.firstStr("title", "rewardTitle", "name").ifEmpty { "Reward" }
            val desc = obj.firstStr("description", "rewardDescription", "rewardDesc")
            val value = obj.str("value")
            val unit = obj.str("unit")
            val iconUrl = obj.str("iconUrl")
            val bgUrl = obj.str("backgroundImageUrl")
            val deadline = obj.firstStr("claimDeadlineAt", "expiryDate", "expiryTime")
            out.add(
                BonusItem(
                    claimIdRaw = rawId,
                    claimIdStr = idStr,
                    status = status,
                    title = title,
                    description = desc,
                    value = value,
                    unit = unit,
                    iconUrl = iconUrl,
                    bgImageUrl = bgUrl,
                    claimDeadlineAt = deadline,
                ),
            )
        }
        return out
    }

    private fun renderLoadingState() {
        contentBox.removeAllViews()
        contentBox.addView(
            Ui.vBox(ctx).apply {
                gravity = Gravity.CENTER
                minimumHeight = Theme.dp(ctx, 260f)
                addView(
                    ProgressBar(ctx).apply {
                        indeterminateTintList = ColorStateList.valueOf(Theme.PURPLE)
                        val sz = Theme.dp(ctx, 32f)
                        layoutParams = LinearLayout.LayoutParams(sz, sz)
                    },
                )
            },
        )
    }

    private fun renderErrorState(message: String) {
        contentBox.removeAllViews()
        contentBox.addView(
            Ui.card(ctx, fill = Theme.WHITE, radiusDp = 14f, borderColor = Theme.CARD_BORDER, padDp = 20f, elevationDp = 1f).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                addView(Ui.tv(ctx, message, 14f, Theme.TEXT_SECONDARY).apply { gravity = Gravity.CENTER })
                addView(Ui.spacer(ctx, 14f))
                addView(Ui.primaryButton(ctx, "Try Again", Theme.PURPLE, 12f, 44f) {
                    loadBonuses(fromSwipe = false)
                })
            },
        )
    }

    private fun renderContent() {
        contentBox.removeAllViews()

        val pending = bonuses.filter { it.status == "PENDING" }
        val history = bonuses.filter { it.status != "PENDING" }

        if (pending.isEmpty()) {
            contentBox.addView(buildEmptyRewardsCard())
        } else {
            for ((idx, item) in pending.withIndex()) {
                if (idx > 0) contentBox.addView(Ui.spacer(ctx, 12f))
                contentBox.addView(buildPendingRewardCard(item))
            }
        }

        contentBox.addView(Ui.spacer(ctx, 14f))
        contentBox.addView(buildHistoryCard(history))
    }

    private fun buildPendingRewardCard(item: BonusItem): View {
        val radiusPx = Theme.dpF(ctx, 14f)
        val wrapper = FrameLayout(ctx).apply {
            background = Theme.roundRect(ctx, Theme.WHITE, 14f, Theme.CARD_BORDER, 1f)
            elevation = Theme.dpF(ctx, 2f)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, outline: Outline) {
                    outline.setRoundRect(0, 0, v.width, v.height, radiusPx)
                }
            }
            clipToOutline = true
        }

        // Optional campaign background image + clean readability scrim
        if (item.bgImageUrl.startsWith("https://")) {
            val bgIv = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                alpha = 0.42f
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                )
            }
            wrapper.addView(bgIv)
            RemoteImage.load(bgIv, item.bgImageUrl, Theme.dp(ctx, 360f), Theme.dp(ctx, 180f))

            // Left-to-right translucent white scrim so title & description stay crisp
            wrapper.addView(
                View(ctx).apply {
                    background = GradientDrawable(
                        GradientDrawable.Orientation.LEFT_RIGHT,
                        intArrayOf(0xF2FFFFFF.toInt(), 0xD4F8F4FC.toInt(), 0x66F5EFFA.toInt()),
                    )
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                },
            )
        } else {
            wrapper.addView(
                View(ctx).apply {
                    background = GradientDrawable(
                        GradientDrawable.Orientation.TL_BR,
                        intArrayOf(Theme.WHITE, 0xFFF7F2FC.toInt()),
                    )
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                },
            )
        }

        val inner = Ui.vBox(ctx).apply {
            val pad = Theme.dp(ctx, 15f)
            setPadding(pad, pad, pad, Theme.dp(ctx, 13f))
        }

        // Top row: Icon badge + Title & Description
        val topRow = Ui.hBox(ctx, Gravity.TOP).apply {
            addView(buildRewardIconView(item, sizeDp = 52f))
            addView(Ui.spacer(ctx, wDp = 12f))
            addView(
                Ui.vBox(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    addView(Ui.tv(ctx, item.title, 15f, Theme.TEXT_PRIMARY, weight = FontWeight.SEMIBOLD))
                    if (item.description.isNotEmpty()) {
                        addView(Ui.spacer(ctx, 4f))
                        addView(
                            Ui.tv(ctx, item.description, 13f, 0xFF3E4352.toInt()).apply {
                                setLineSpacing(Theme.dpF(ctx, 2.5f), 1f)
                            },
                        )
                    }
                },
            )
        }
        inner.addView(topRow)
        inner.addView(Ui.spacer(ctx, 13f))
        inner.addView(Ui.hDivider(ctx, 0x1F202430))
        inner.addView(Ui.spacer(ctx, 11f))

        // Footer row: Claim deadline (left) + Claim Now button with inline spinner (right)
        val deadlineFormatted = NepalTime.formatClaimDeadline(item.claimDeadlineAt)
        val isClaimingThis = claimingId != null && claimingId == item.claimIdStr

        val btnSpinner = ProgressBar(ctx).apply {
            indeterminateTintList = ColorStateList.valueOf(Theme.WHITE)
            val sz = Theme.dp(ctx, 16f)
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply { marginEnd = Theme.dp(ctx, 7f) }
            visibility = if (isClaimingThis) View.VISIBLE else View.GONE
        }
        val btnLabel = Ui.tv(
            ctx,
            if (isClaimingThis) "Claiming…" else "Claim Now",
            13.5f,
            Theme.WHITE,
            weight = FontWeight.SEMIBOLD,
            maxLines = 1,
        )
        val claimBtn = Ui.hBox(ctx, Gravity.CENTER).apply {
            background = Theme.ripple(Theme.roundRect(ctx, Theme.PURPLE, 10f))
            minimumWidth = Theme.dp(ctx, 114f)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Theme.dp(ctx, 40f))
            val hp = Theme.dp(ctx, 18f)
            setPadding(hp, 0, hp, 0)
            isClickable = true
            isEnabled = claimingId == null
            alpha = if (claimingId != null && !isClaimingThis) 0.55f else 1f
            Ui.attachPressScale(this)
            addView(btnSpinner)
            addView(btnLabel)
            setOnClickListener {
                if (claimingId != null) return@setOnClickListener
                performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                triggerClaim(item, this, btnLabel, btnSpinner)
            }
        }

        val footer = Ui.hBox(ctx, Gravity.CENTER_VERTICAL).apply {
            if (deadlineFormatted.isNotEmpty()) {
                addView(
                    Ui.vBox(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            marginEnd = Theme.dp(ctx, 10f)
                        }
                        addView(Ui.tv(ctx, "Claim before", 11.5f, Theme.TEXT_MUTED, weight = FontWeight.MEDIUM))
                        addView(Ui.spacer(ctx, 2f))
                        addView(Ui.tv(ctx, deadlineFormatted, 12.5f, 0xFF3E4352.toInt(), weight = FontWeight.MEDIUM))
                    },
                )
            } else {
                addView(Ui.weightSpacer(ctx))
            }
            addView(claimBtn)
        }
        inner.addView(footer)

        wrapper.addView(inner)
        return wrapper
    }

    private fun buildRewardIconView(item: BonusItem, sizeDp: Float): View {
        val sz = Theme.dp(ctx, sizeDp)
        val box = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(sz, sz)
        }

        // Clean Ncell purple fallback badge (displays value + unit or gift glyph)
        val fallback = Ui.vBox(ctx).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(Theme.PURPLE, 0xFF4A148C.toInt()),
            ).apply { cornerRadius = Theme.dpF(ctx, 12f) }
            layoutParams = FrameLayout.LayoutParams(sz, sz)
            if (item.value.isNotEmpty()) {
                addView(
                    Ui.tv(ctx, item.value, 14f, Theme.WHITE, weight = FontWeight.BOLD, maxLines = 1).apply {
                        gravity = Gravity.CENTER
                    },
                )
                if (item.unit.isNotEmpty()) {
                    addView(
                        Ui.tv(ctx, item.unit, 10f, 0xFFE8D5FA.toInt(), weight = FontWeight.SEMIBOLD, maxLines = 1).apply {
                            gravity = Gravity.CENTER
                        },
                    )
                }
            } else {
                val isz = Theme.dp(ctx, sizeDp * 0.48f)
                addView(
                    Ui.iconView(ctx, IconType.GIFT, Theme.WHITE, sizeDp * 0.48f, 1.7f),
                    LinearLayout.LayoutParams(isz, isz),
                )
            }
        }
        box.addView(fallback)

        if (item.iconUrl.startsWith("https://")) {
            val iv = ImageView(ctx).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                visibility = View.GONE
                layoutParams = FrameLayout.LayoutParams(sz, sz)
            }
            box.addView(iv)
            RemoteImage.load(iv, item.iconUrl, sz, sz) { ok ->
                if (ok) {
                    iv.visibility = View.VISIBLE
                    fallback.visibility = View.GONE
                }
            }
        }
        return box
    }

    private fun buildEmptyRewardsCard(): View =
        Ui.card(ctx, fill = Theme.WHITE, radiusDp = 14f, borderColor = Theme.CARD_BORDER, padDp = 24f, elevationDp = 1f).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            val badgeSz = Theme.dp(ctx, 56f)
            addView(
                FrameLayout(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(badgeSz, badgeSz)
                    background = Theme.circle(ctx, 0xFFF3EBFA.toInt())
                    val isz = Theme.dp(ctx, 26f)
                    addView(
                        Ui.iconView(ctx, IconType.GIFT, Theme.PURPLE, 26f, 1.7f),
                        FrameLayout.LayoutParams(isz, isz, Gravity.CENTER),
                    )
                },
            )
            addView(Ui.spacer(ctx, 14f))
            addView(Ui.tv(ctx, "No rewards available!", 16f, Theme.TEXT_PRIMARY, weight = FontWeight.SEMIBOLD).apply {
                gravity = Gravity.CENTER
            })
            addView(Ui.spacer(ctx, 6f))
            addView(
                Ui.tv(ctx, "Campaign and Play & Win rewards you earn will appear here ready to claim.", 13.5f, Theme.TEXT_SECONDARY).apply {
                    gravity = Gravity.CENTER
                    setLineSpacing(Theme.dpF(ctx, 2f), 1f)
                },
            )
            addView(Ui.spacer(ctx, 18f))
            addView(
                Ui.primaryButton(ctx, "Explore Packs", Theme.PURPLE, 12f, 44f) {
                    app.pop()
                    app.openMainTab(MainTab.PACKS)
                },
            )
        }

    private fun buildHistoryCard(history: List<BonusItem>): View {
        val card = Ui.card(ctx, fill = Theme.WHITE, radiusDp = 14f, borderColor = Theme.CARD_BORDER, padDp = 0f, elevationDp = 1f)
        val chevron = Ui.iconView(ctx, IconType.CHEVRON_DOWN, Theme.TEXT_PRIMARY, 18f, 1.8f).apply {
            rotation = if (historyExpanded) 180f else 0f
        }
        val bodyContainer = Ui.vBox(ctx).apply {
            visibility = if (historyExpanded) View.VISIBLE else View.GONE
            val hp = Theme.dp(ctx, 16f)
            setPadding(hp, 0, hp, Theme.dp(ctx, 16f))
        }

        val headerRow = Ui.hBox(ctx, Gravity.CENTER_VERTICAL).apply {
            background = Theme.ripple(Theme.roundRect(ctx, Color.TRANSPARENT, 14f))
            setPadding(Theme.dp(ctx, 16f), Theme.dp(ctx, 15f), Theme.dp(ctx, 16f), Theme.dp(ctx, 15f))
            isClickable = true
            addView(Ui.tv(ctx, "Reward History", 15f, Theme.TEXT_PRIMARY, weight = FontWeight.SEMIBOLD))
            if (history.isNotEmpty()) {
                addView(Ui.spacer(ctx, wDp = 7f))
                addView(
                    Ui.tv(ctx, history.size.toString(), 11f, Theme.PURPLE, weight = FontWeight.SEMIBOLD).apply {
                        background = Theme.roundRect(ctx, 0xFFECE0F8.toInt(), 10f)
                        setPadding(Theme.dp(ctx, 6.5f), Theme.dp(ctx, 1.5f), Theme.dp(ctx, 6.5f), Theme.dp(ctx, 1.5f))
                    },
                )
            }
            addView(Ui.weightSpacer(ctx))
            addView(chevron)
            setOnClickListener {
                historyExpanded = !historyExpanded
                bodyContainer.visibility = if (historyExpanded) View.VISIBLE else View.GONE
                chevron.animate()
                    .rotation(if (historyExpanded) 180f else 0f)
                    .setDuration(200L)
                    .setInterpolator(Anim.appleEase)
                    .start()
            }
        }
        card.addView(headerRow)

        if (history.isEmpty()) {
            bodyContainer.addView(
                Ui.tv(ctx, "No reward history to show", 13.5f, Theme.TEXT_MUTED).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, Theme.dp(ctx, 12f), 0, Theme.dp(ctx, 14f))
                },
            )
        } else {
            for ((idx, item) in history.withIndex()) {
                if (idx > 0) {
                    bodyContainer.addView(Ui.spacer(ctx, 10f))
                    bodyContainer.addView(Ui.hDivider(ctx, Theme.DIVIDER))
                    bodyContainer.addView(Ui.spacer(ctx, 10f))
                }
                bodyContainer.addView(buildHistoryRow(item))
            }
        }
        card.addView(bodyContainer)
        return card
    }

    private fun buildHistoryRow(item: BonusItem): View {
        val (label, bg, border, fg) = when (item.status) {
            "CLAIMED", "SUCCESS" -> Quad("Claimed", 0xFFF3EBFA.toInt(), 0xFFD9C2F0.toInt(), Theme.PURPLE)
            "EXPIRED" -> Quad("Expired", 0xFFFDECEC.toInt(), 0xFFF5B8B8.toInt(), Theme.RED)
            else -> Quad(readableStatus(item.status), 0xFFF3EBFA.toInt(), 0xFFD9C2F0.toInt(), Theme.PURPLE)
        }
        return Ui.hBox(ctx, Gravity.CENTER_VERTICAL).apply {
            addView(buildRewardIconView(item, sizeDp = 42f))
            addView(Ui.spacer(ctx, wDp = 11f))
            addView(
                Ui.vBox(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = Theme.dp(ctx, 8f)
                    }
                    addView(Ui.tv(ctx, item.title, 14f, Theme.TEXT_PRIMARY, weight = FontWeight.SEMIBOLD, maxLines = 2))
                    if (item.description.isNotEmpty()) {
                        addView(Ui.spacer(ctx, 2.5f))
                        addView(Ui.tv(ctx, item.description, 12.5f, Theme.TEXT_SECONDARY, maxLines = 3))
                    }
                },
            )
            addView(
                Ui.tv(ctx, label, 11.5f, fg, weight = FontWeight.SEMIBOLD, maxLines = 1).apply {
                    background = Theme.roundRect(ctx, bg, 10f, border, 1f)
                    setPadding(Theme.dp(ctx, 9f), Theme.dp(ctx, 3.5f), Theme.dp(ctx, 9f), Theme.dp(ctx, 3.5f))
                },
            )
        }
    }

    private fun triggerClaim(
        item: BonusItem,
        btn: LinearLayout,
        btnLabel: TextView,
        btnSpinner: ProgressBar,
    ) {
        val claimId = item.claimIdRaw ?: run {
            Ui.toast(ctx, "Missing reward claim ID")
            return
        }
        claimingId = item.claimIdStr
        btn.isEnabled = false
        btnSpinner.visibility = View.VISIBLE
        btnLabel.text = "Claiming…"

        launch(
            work = { app.auth.authenticated { AccountApi.claimBonus(it, claimId) } },
            onSuccess = { resp ->
                claimingId = null
                val hdr = resp.optJSONObject("responseHeader")
                val serverMsg = hdr?.firstStr("responseDesc", "responseDescDisplay").orEmpty()
                showClaimSuccessSheet(item, serverMsg)
                onRewardClaimed?.invoke()
                loadBonuses(fromSwipe = false)
            },
            onError = { err ->
                claimingId = null
                btn.isEnabled = true
                btnSpinner.visibility = View.GONE
                btnLabel.text = "Claim Now"
                Ui.toast(ctx, err.message ?: "Failed to claim reward")
            },
        )
    }

    private fun showClaimSuccessSheet(item: BonusItem, serverMsg: String) {
        app.showBottomSheet("Reward Claimed") { dismiss ->
            Ui.vBox(ctx).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                val hp = Theme.dp(ctx, 22f)
                setPadding(hp, Theme.dp(ctx, 14f), hp, Theme.dp(ctx, 22f))

                val check = AnimatedCheckView(ctx, Theme.PURPLE)
                val circleSz = Theme.dp(ctx, 64f)
                val circle = FrameLayout(ctx).apply {
                    layoutParams = LinearLayout.LayoutParams(circleSz, circleSz)
                    background = Theme.circle(ctx, 0xFFF3EBFA.toInt())
                    scaleX = 0.72f
                    scaleY = 0.72f
                    alpha = 0f
                    val isz = Theme.dp(ctx, 32f)
                    addView(check, FrameLayout.LayoutParams(isz, isz, Gravity.CENTER))
                }
                addView(circle)
                circle.post {
                    circle.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .alpha(1f)
                        .setDuration(260L)
                        .setInterpolator(Anim.appleEase)
                        .start()
                    check.play(delayMs = 80L)
                }

                addView(Ui.spacer(ctx, 16f))
                addView(
                    Ui.tv(ctx, "You got ${item.title}!", 17.5f, Theme.TEXT_PRIMARY, weight = FontWeight.SEMIBOLD).apply {
                        gravity = Gravity.CENTER
                    },
                )
                val sub = item.description.ifEmpty { serverMsg }
                if (sub.isNotEmpty()) {
                    addView(Ui.spacer(ctx, 6f))
                    addView(
                        Ui.tv(ctx, sub, 13.5f, Theme.TEXT_SECONDARY).apply {
                            gravity = Gravity.CENTER
                            setLineSpacing(Theme.dpF(ctx, 2f), 1f)
                        },
                    )
                }
                addView(Ui.spacer(ctx, 20f))
                addView(
                    Ui.primaryButton(ctx, "Done", Theme.PURPLE, 12f, 46f) {
                        dismiss()
                    },
                )
            }
        }
    }

    private fun readableStatus(raw: String): String {
        val clean = raw.trim().replace('_', ' ').lowercase(Locale.US)
        if (clean.isEmpty()) return "Unknown"
        return clean.replaceFirstChar { it.uppercaseChar() }
    }

    private data class Quad(val label: String, val bg: Int, val border: Int, val fg: Int)

    private class AnimatedCheckView(ctx: Context, tint: Int) : View(ctx) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fullPath = Path()
        private val drawnPath = Path()
        private val measure = PathMeasure()
        private var progress = 0f
        private var animator: ValueAnimator? = null

        fun play(delayMs: Long = 0L) {
            animator?.cancel()
            progress = 0f
            invalidate()
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                startDelay = delayMs
                duration = 280L
                interpolator = Anim.appleEase
                addUpdateListener {
                    progress = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            fullPath.reset()
            val s = minOf(w, h) / 24f
            if (s <= 0f) return
            val ox = (w - 24f * s) / 2f
            val oy = (h - 24f * s) / 2f
            paint.strokeWidth = 2.4f * s
            fullPath.moveTo(ox + 4.8f * s, oy + 12.4f * s)
            fullPath.lineTo(ox + 9.6f * s, oy + 17.2f * s)
            fullPath.lineTo(ox + 19.2f * s, oy + 7.2f * s)
            measure.setPath(fullPath, false)
        }

        override fun onDetachedFromWindow() {
            animator?.cancel()
            animator = null
            super.onDetachedFromWindow()
        }

        override fun onDraw(canvas: Canvas) {
            val len = measure.length
            if (len <= 0f || progress <= 0f) return
            drawnPath.reset()
            measure.getSegment(0f, len * progress, drawnPath, true)
            drawnPath.rLineTo(0f, 0f)
            canvas.drawPath(drawnPath, paint)
        }
    }

    companion object {
        const val CACHE_KEY = "claimable_bonuses"
    }
}
