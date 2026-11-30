package io.github.kotoriinsky.tsuzuri.ui.tile

import android.app.Activity
import android.app.BroadcastOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import io.github.kotoriinsky.tsuzuri.core.PickupReturn

/**
 * 取码岛凭证卡的返回手势代理：透明、不可触摸、不进最近任务，自己什么都不画。
 *
 * 凭证卡是 SystemUI 的悬浮窗，没有 Task；HyperOS 的边缘返回手势由启动器原生进程判定，
 * 对没有 Task 的焦点窗口一律取消（`BackGesture BLOCKED by classic nav: invoke_back_enable=false`，
 * 2026-11-30 真机日志，docs/103 §11.3）。卡片显示期间 SystemUI 把它垫在卡片下面：
 * 返回手势 / 返回键落到这里，转成 [PickupReturn.ACTION_PROOF_BACK] 发回 SystemUI
 * （整页预览 → 卡片，卡片 → 收起）；卡片收起时 SystemUI 发 [PickupReturn.ACTION_PROOF_FINISH] 让它结束。
 *
 * 清单里要求启动方持有 `STATUS_BAR_SERVICE`（只有 SystemUI / 系统能拉起），结束广播同样只收持该权限的发送方。
 */
class PickupProofBackActivity : Activity() {

    private var receiver: BroadcastReceiver? = null
    private var backCallback: OnBackInvokedCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        noTransition(open = true)
        // 触摸全交给盖在上面的凭证卡；这里只接返回
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
        // 老的 Translucent 主题不自己画系统栏背景，系统会替它在状态栏画一条黑底，盖在凭证卡上面
        // （2026-11-30 真机）。改成自己画、全透明、内容铺到系统栏下面。
        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
        @Suppress("DEPRECATION")
        window.statusBarColor = Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = Color.TRANSPARENT
        window.isStatusBarContrastEnforced = false
        window.isNavigationBarContrastEnforced = false
        window.setDecorFitsSystemWindows(false)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        val r = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) = finish()
        }
        registerReceiver(r, IntentFilter(PickupReturn.ACTION_PROOF_FINISH), PickupReturn.SENDER_PERMISSION, null, RECEIVER_EXPORTED)
        receiver = r
        if (Build.VERSION.SDK_INT >= 33) {
            val cb = OnBackInvokedCallback { forwardBack() }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
            backCallback = cb
        }
    }

    @Deprecated("API 33 以下的返回键入口")
    override fun onBackPressed() = forwardBack()

    private fun forwardBack() {
        runCatching {
            val options = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle()
            sendBroadcast(Intent(PickupReturn.ACTION_PROOF_BACK).setPackage(SYSTEM_UI), null, options)
        }.onFailure { finish() }
    }

    override fun finish() {
        super.finish()
        noTransition(open = false)
    }

    override fun onDestroy() {
        receiver?.let { runCatching { unregisterReceiver(it) } }
        receiver = null
        if (Build.VERSION.SDK_INT >= 33) backCallback?.let { runCatching { onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it) } }
        backCallback = null
        super.onDestroy()
    }

    /** 进出都不要过渡动画：它是看不见的。 */
    private fun noTransition(open: Boolean) {
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(if (open) OVERRIDE_TRANSITION_OPEN else OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private companion object {
        const val SYSTEM_UI = "com.android.systemui"
    }
}
