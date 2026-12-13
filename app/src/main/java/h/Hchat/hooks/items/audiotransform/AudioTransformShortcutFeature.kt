package h.Hchat.hooks.items.audiotransform

import android.app.Activity
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.ImageButton
import android.widget.Toast
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.core.BaseFeature
import h.Hchat.hooks.core.FeatureContext
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.utils.KavaReflector
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/** Play 8.0.80: e1(Context, AttributeSet) initializes B/c59; public dispatch preserves native listeners. */
class AudioTransformShortcutFeature : BaseFeature() {
    private data class Binding(val footer: WeakReference<View>, val wasLongClickable: Boolean,
                               var listenerChanged: Boolean = false)
    private val bindings = WeakHashMap<View, Binding>()
    private val sessions = mutableSetOf<AudioTransformShortcutSession>()
    @Volatile private var active = false
    private var footerClass: Class<*>? = null

    override fun featureId() = ID
    override fun name() = "加号长按文件转语音"

    override fun onFeatureInstall(context: FeatureContext) {
        val version = runCatching { context.hostContext().packageManager.getPackageInfo("com.tencent.mm", 0).versionName }
            .onFailure { ShortcutDiagnostics.error("install.version", it) }.getOrNull()
        if (version != "8.0.80") return
        val clazz = KavaReflector.loadClass(CHAT_FOOTER, context.hostClassLoader())
            ?: return ShortcutDiagnostics.error("install.footer-class")
        footerClass = clazz
        active = true
        // No mListenerInfo / mOnLongClickListener access and no replacement listener:
        // if our action cannot run, proceed with the exact original native dispatch.
        HookRegistry.get().hook(View::class.java.getDeclaredMethod("performLongClick"), object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!active || Looper.myLooper() != Looper.getMainLooper()) return
                val plus = param.thisObject as? View ?: return
                val binding = bindings[plus] ?: return
                if (open(plus, binding)) {
                    plus.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                    param.result = true
                }
            }
        })
        HookRegistry.get().hook(View::class.java.getDeclaredMethod("setOnLongClickListener", View.OnLongClickListener::class.java), object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val view = param.thisObject as? View ?: return
                if (Looper.myLooper() == Looper.getMainLooper()) bindings[view]?.listenerChanged = true
            }
        })
        for (method in listOf(clazz.getDeclaredMethod("onAttachedToWindow"),
            clazz.getDeclaredMethod("e1", android.content.Context::class.java, android.util.AttributeSet::class.java))) {
            HookRegistry.get().hook(method, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    (param.thisObject as? View)?.post { runCatching { if (active) bind(param.thisObject as View) }.onFailure { ShortcutDiagnostics.error("bind.lifecycle", it) } }
                }
            })
        }
        HookRegistry.get().hook(clazz.getDeclaredMethod("onDetachedFromWindow"), object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val footer = param.thisObject as? View
                sessions.toList().filter { it.footer.get() === footer }.forEach { it.cancel() }
                bindings.entries.filter { it.value.footer.get() === footer }.map { it.key }.forEach(::unbind)
            }
        })
        HookRegistry.get().hook(Activity::class.java.getDeclaredMethod("onResume"), object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val activity = param.thisObject as? Activity
                activity?.window?.decorView?.post { if (active) scan(activity.window?.decorView) }
            }
        })
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            if (active) scan(WeChatApis.currentActivity()?.currentActivity()?.window?.decorView)
        }
    }

    private fun scan(view: View?) {
        if (view == null) return
        if (footerClass?.isInstance(view) == true) bind(view)
        if (view is ViewGroup) for (i in 0 until view.childCount) scan(view.getChildAt(i))
    }

    private fun bind(footer: View) {
        if (!footer.isAttachedToWindow || footerClass?.isInstance(footer) != true) return
        val plus = footer.findViewById<View>(PLUS_ID) as? ImageButton
            ?: return ShortcutDiagnostics.error("bind.plus-missing")
        val entry = runCatching { plus.resources.getResourceEntryName(plus.id) }
            .onFailure { ShortcutDiagnostics.error("bind.resource", it) }.getOrNull()
        if (entry != "c59" || bindings.containsKey(plus)) return
        bindings[plus] = Binding(WeakReference(footer), plus.isLongClickable)
        plus.isLongClickable = true
    }

    private fun open(plus: View, binding: Binding): Boolean {
        val footer = binding.footer.get() ?: return false
        if (footer.findViewById<View>(PLUS_ID) !== plus || !plus.isShown || !plus.isAttachedToWindow ||
            AudioTransformShortcutOwnership.footerAncestor(plus) !== footer || plus.rootView !== footer.rootView ||
            plus.windowToken == null || plus.windowToken !== footer.windowToken) return false
        return runCatching {
            val activity = AudioTransformShortcutOwnership.owner(footer)
                ?: return@runCatching false.also { ShortcutDiagnostics.error("capture.footer-activity") }
            val target = AudioTransformShortcutTarget.capture(activity, footer)
            if (target == null) {
                Toast.makeText(activity, "无法安全确认当前聊天，请稍后重试（不会发送）", Toast.LENGTH_SHORT).show()
                return@runCatching false
            }
            if (sessions.isEmpty()) {
                val session = AudioTransformShortcutSession(activity, footer, target) { sessions.remove(it) }
                sessions.add(session)
                session.launch()
            }
            true
        }.onFailure { ShortcutDiagnostics.error("open", it) }.getOrDefault(false)
    }

    private fun unbind(view: View) {
        val binding = bindings.remove(view) ?: return
        // Never remove/overwrite native or third-party listeners. Restore only our flag lease.
        if (!binding.listenerChanged) view.isLongClickable = binding.wasLongClickable
    }

    override fun onFeatureDestroy(context: FeatureContext) {
        active = false
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            sessions.toList().forEach { it.cancel() }
            bindings.keys.toList().forEach(::unbind)
        }
    }

    companion object {
        const val ID = "audio_transform_shortcut"
        internal const val CHAT_FOOTER = "com.tencent.mm.pluginsdk.ui.chat.ChatFooter"
        private const val PLUS_ID = 0x7f0a0f56
    }
}
