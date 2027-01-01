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
        row.setOnClickListener {
            if (claims.enabled(reward)) {
                claims.toggle(reward,null)
                refreshers.forEach { it() }
                return@setOnClickListener
            }
            launchWithLoader(
                work = { claims.preview(reward) },
                onSuccess = { preview ->
                    val pack = preview.candidate?.pack
                    val text = if (pack == null) preview.note else
                        "${pack.title} · Rs. 0\n${pack.validity}\n${pack.detail.take(240)}\nCode ${pack.code}\n${preview.note}"
                    if (pack == null && reward == Reward.DATA) {
                        app.showDialog("Daily 100 MB",text,negativeLabel="",positiveLabel="OK")
                    } else {
                        app.showDialog(reward.label,"$text\n\nEnable automatic free claims for ••••${number.takeLast(4)}? The first check can run immediately.",
                            "Cancel","Enable") {
                            if (app.store.activeMsisdnHint() == number) {
                                claims.toggle(reward,preview)
                                refreshers.forEach { it() }
                                if (Build.VERSION.SDK_INT >= 33) (ctx as Activity).requestPermissions(
                                    arrayOf("android.permission.POST_NOTIFICATIONS"), 551)
                            }
                        }
                    }
                },
                onError = { app.showDialog("Preview failed",it.message ?: "Try again",negativeLabel="",positiveLabel="OK") })
        }
        card.addView(Ui.spacer(ctx,9f))
        card.addView(row)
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
