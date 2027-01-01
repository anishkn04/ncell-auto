package com.ncell.mod.ui.screens

import android.app.Activity
import android.os.Build
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.Switch
import com.ncell.mod.*
import com.ncell.mod.ui.*
import java.time.Duration

fun HomeScreen.claimCard(): View {
    val ctx = app.ctx
    val owner = ctx.applicationContext as AutoApp
    val card = Ui.card(ctx)
    val number = app.store.activeMsisdnHint() ?: return card.apply { visibility = View.GONE }
    val claims = owner.claims(number)
    val refreshers = mutableListOf<() -> Unit>()
    card.addView(Ui.tv(ctx,"Auto-claims",17f,Theme.PURPLE,true))
    for (reward in Reward.entries) {
        val row = Ui.hBox(ctx,Gravity.CENTER_VERTICAL)
        val copy = Ui.vBox(ctx)
        copy.addView(Ui.tv(ctx,reward.label,15f,bold=true))
        val status = Ui.tv(ctx,"",12.5f,Theme.TEXT_SECONDARY)
        copy.addView(Ui.spacer(ctx,3f))
        copy.addView(status)
        row.addView(copy,LinearLayout.LayoutParams(0,-2,1f))
        val toggle = Switch(ctx).apply {
            contentDescription = reward.label
            minimumHeight = Theme.dp(ctx,48f)
            isClickable = false
            isFocusable = false
        }
        row.addView(toggle)
        val update = {
            val on = claims.enabled(reward)
            toggle.isChecked = on
            val time = claims.scheduled(reward)
            val wait = Duration.ofMillis(time - System.currentTimeMillis()).toMinutes()
            val next = if (wait <= 0) "Check queued" else "Next check ${stamp(time)} · ${wait/60}h ${wait%60}m"
            status.text = if (on) "${claims.note(reward)}\n$next" else "Off · Tap to preview"
        }
        refreshers.add(update)
        fun enable(skipUntil: Long? = null) {
            launchWithLoader(
                work = { claims.setupPreview(reward) },
                onSuccess = { preview ->
                    val pack = preview.candidate?.pack
                    val text = if (pack == null && skipUntil != null && preview.savedPin != null) "Daily 100 MB is unavailable now. The saved pack (5021027) must be free when checked." else if (pack == null) preview.note else
                        "${pack.title} · Rs. 0\n${pack.validity}\n${pack.detail.take(240)}\nCode ${pack.code}\n${preview.note}" +
                            if (preview.historyVerified) "" else "\n\nNcell's history check failed. If you claimed this pack elsewhere recently, wait until you're eligible before enabling."
                    if (pack == null && reward == Reward.DATA && preview.savedPin == null) {
                        app.showDialog("Daily 100 MB",text,negativeLabel="",positiveLabel="OK")
                    } else {
                        val prompt = if (skipUntil == null) {
                            "Enable automatic free claims for ••••${number.takeLast(4)}? The first check can run immediately."
                        } else {
                            "Enable Daily 100 MB for ••••${number.takeLast(4)} and skip ${day(skipUntil).minusDays(1)}? First check at ${stamp(maxOf(skipUntil,preview.eligible))} Nepal time."
                        }
                        app.showDialog(reward.label,"$text\n\n$prompt",
                            "Cancel",if (skipUntil == null) "Enable" else "Enable & skip") {
                            if (skipUntil != null && skipUntil != resumeAfterTomorrow(System.currentTimeMillis())) {
                                Ui.toast(ctx,"The date changed. Choose the day again.")
                            } else if (app.store.activeMsisdnHint() == number) {
                                claims.toggle(reward,preview,skipUntil)
                                refreshers.forEach { it() }
                                if (Build.VERSION.SDK_INT >= 33) (ctx as Activity).requestPermissions(
                                    arrayOf("android.permission.POST_NOTIFICATIONS"), 551)
                            }
                        }
                    }
                },
                onError = { app.showDialog("Preview failed",it.message ?: "Try again",negativeLabel="",positiveLabel="OK") })
        }
        row.setOnClickListener {
            if (claims.enabled(reward)) {
                claims.toggle(reward,null)
                refreshers.forEach { it() }
                return@setOnClickListener
            }
            enable()
        }
        card.addView(Ui.spacer(ctx,9f))
        card.addView(row)
        if (reward == Reward.DATA) {
            val action = Ui.tv(ctx,"Skip a day",14f,Theme.PURPLE,true).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = Theme.dp(ctx,44f)
                setOnClickListener {
                    val now = System.currentTimeMillis()
                    if (!claims.enabled(reward)) {
                        enable(resumeAfterTomorrow(now))
                        return@setOnClickListener
                    }
                    val undo = claims.resumeAt() > now
                    val target = if (undo) 0L else resumeAfterTomorrow(now)
                    val message = if (undo) {
                        "Restore the regular 100 MB schedule? If eligible, a check may run immediately."
                    } else {
                        "Skip the 100 MB claim on ${day(target).minusDays(1)} and check again at ${stamp(target)} Nepal time. Shake & Win stays on its usual schedule."
                    }
                    app.showDialog(if (undo) "Undo skip?" else "Skip a day?",message,
                        "Cancel",if (undo) "Undo skip" else "Skip a day") {
                        if (undo || target == resumeAfterTomorrow(System.currentTimeMillis())) {
                            claims.setResumeAt(target)
                        } else Ui.toast(ctx,"The date changed. Choose the day again.")
                        refreshers.forEach { it() }
                    }
                }
            }
            refreshers.add {
                val resume = claims.resumeAt()
                action.text = if (claims.enabled(reward) && resume > System.currentTimeMillis())
                    "Undo skip · Resume ${stamp(resume)}" else "Skip a day"
            }
            card.addView(action)
        }
    }
    card.addView(Ui.spacer(ctx,9f))
    card.addView(Ui.primaryButton(ctx,"Preview free offers",heightDp=40f) {
        launchWithLoader(work = {
            Reward.entries.joinToString("\n\n") { reward ->
                val detail = runCatching {
                    val check = claims.preview(reward)
                    val p = check.candidate?.pack
                    if (p == null) check.note else "${p.title} · Rs. 0\n${p.code} · ${check.note}"
                }.getOrElse { it.message ?: "Check failed" }
                "${reward.label}\n$detail"
            }
        }, onSuccess = {
            app.showDialog("Preview only","$it\n\nThis check does not subscribe.",negativeLabel="",positiveLabel="OK")
        }, onError = { Ui.toast(ctx,"Unable to check offers") })
    })
    val ticker = object : Runnable {
        override fun run() {
            refreshers.forEach { it() }
            if (card.isAttachedToWindow) card.postDelayed(this, 5000)
        }
    }
    card.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) {
            ticker.run()
            if (Reward.entries.any(claims::enabled)) claims.schedule()
        }
        override fun onViewDetachedFromWindow(v: View) { v.removeCallbacks(ticker) }
    })
    return card
}
