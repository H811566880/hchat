package h.Hchat.hooks.items.audiotransform

import android.app.Activity
import android.app.AlertDialog
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import android.content.Intent
import android.content.Context
import android.content.ContextWrapper
import java.util.Collections
import java.util.IdentityHashMap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.view.View
import android.widget.Toast
import h.Hchat.hooks.api.core.WeChatApis
import h.Hchat.hooks.core.HookRegistry
import h.Hchat.media.AudioTransformBridge
import h.Hchat.media.AudioTransformBridge
import java.io.File
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean

/** Identity proof, not a getActivity/context/last-chat fallback. Getter errors fail closed. */
internal object AudioTransformShortcutOwnership {
    private fun footerType(footer: View): Class<*>? = generateSequence(footer.javaClass as Class<*>?) { it.superclass }
        .firstOrNull { it.name == AudioTransformShortcutFeature.CHAT_FOOTER }

    private fun contextActivity(context: Context): Activity? {
        val seen = Collections.newSetFromMap(IdentityHashMap<Context, Boolean>())
        var current = context
        while (seen.add(current)) {
            if (current is Activity) return current
            current = (current as? ContextWrapper)?.baseContext ?: return null
        }
        return null
    }

    fun contains(ancestor: View, child: View): Boolean {
        val seen = Collections.newSetFromMap(IdentityHashMap<View, Boolean>())
        var node: View? = child
        while (node != null && seen.add(node)) {
            if (node === ancestor) return true
            node = node.parent as? View
        }
        return false
    }

    fun footerAncestor(child: View): View? {
        val seen = Collections.newSetFromMap(IdentityHashMap<View, Boolean>())
        var node = child.parent as? View
        while (node != null && seen.add(node)) {
            if (footerType(node) != null) return node
            node = node.parent as? View
        }
        return null
    }

    fun owner(footer: View): Activity? {
        val actual = contextActivity(footer.context) ?: return null
        return actual.takeIf { owns(it, footer) }
    }

    fun owns(activity: Activity, footer: View): Boolean = runCatching {
        val type = footerType(footer) ?: return@runCatching false
        if (Looper.myLooper() != Looper.getMainLooper() || activity.isFinishing || activity.isDestroyed ||
            contextActivity(footer.context) !== activity ||
            WeChatApis.currentActivity()?.currentActivity() !== activity) return@runCatching false
        val decor = activity.window?.decorView ?: return@runCatching false
        if (!footer.isAttachedToWindow || !footer.isShown || !decor.isAttachedToWindow ||
            footer.rootView !== decor || !contains(decor, footer) || footer.windowToken == null ||
            footer.windowToken !== decor.windowToken) return@runCatching false
        // Play getter reads nullable G3, not onResume's D3. A non-null mismatch is never waived.
        val reported = type.getMethod("getActivity").invoke(footer)
        reported == null || reported === activity
    }.onFailure { ShortcutDiagnostics.error("capture.footer-ownership", it) }.getOrDefault(false)

    fun talker(footer: View): String? = runCatching {
        // Play DEX: public setUserName(String) writes this exact field. No cached page/Intent fallback.
        val field = footerType(footer)?.getDeclaredField("d") ?: return@runCatching null
        if (field.type != String::class.java) return@runCatching null
        field.isAccessible = true
        (field.get(footer) as? String)?.takeIf { it.isNotBlank() && it == it.trim() }
    }.onFailure { ShortcutDiagnostics.error("capture.footer-talker", it) }.getOrNull()
}

internal data class AudioTransformShortcutTarget(val talker: String, val title: String) {
    companion object {
        fun capture(activity: Activity, footer: View, requireFocus: Boolean = true): AudioTransformShortcutTarget? {
            if (!AudioTransformShortcutOwnership.owns(activity, footer) ||
                (requireFocus && !footer.hasWindowFocus())) return null
            val page = WeChatApis.chatPage() ?: return null
            if (!page.isAvailable || !page.isInChatPage) return null
            val id = page.currentTalker().trim()
            if (id.isEmpty() || AudioTransformShortcutOwnership.talker(footer) != id) return null
            val contacts = WeChatApis.contacts() ?: return null
            val contact = contacts.getContact(id) ?: return null
            if (contact.isOfficialAccount() || (!contact.isGroup() && !contact.isFriend()) || contact.wxId != id) return null
            return AudioTransformShortcutTarget(id, page.currentTitle().ifBlank { id })
        }
    }
}

/** One owner, one file, and one explicit post-conversion send action. All state lives on main. */
internal class AudioTransformShortcutSession(
    activity: Activity,
    footer: View,
    private val target: AudioTransformShortcutTarget,
    private val onClosed: (AudioTransformShortcutSession) -> Unit
) {
    private val activity = WeakReference(activity)
    val footer = WeakReference(footer)
    private val main = Handler(Looper.getMainLooper())
    private val cancelled = AtomicBoolean(false)
    private val hooks = mutableListOf<XC_MethodHook.Unhook>()
    private var pickerPending = true
    private var dialog: AlertDialog? = null
    private var worker: Thread? = null
    private var batch: AudioTransformSegmentBatch? = null
    private var sentCount = 0
    private var sending = false
    private var closed = false

    fun launch() {
        val owner = activity.get() ?: return cancel()
        if (AudioTransformShortcutTarget.capture(owner, footer.get() ?: return cancel()) != target) return cancel()
        try {
            hooks.add(XposedBridge.hookAllMethods(Activity::class.java, "onPause", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!pickerPending && param.thisObject === activity.get()) cancel()
                }
            }).first())
            val footerType = generateSequence(footer.get()?.javaClass as Class<*>?) { it.superclass }
                .first { it.name == AudioTransformShortcutFeature.CHAT_FOOTER }
            hooks.addAll(XposedBridge.hookAllMethods(footerType, "setUserName", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.thisObject === footer.get() && param.args.getOrNull(0) != target.talker) cancel()
                }
            }))
            var clazz: Class<*>? = owner.javaClass
            while (clazz != null && Activity::class.java.isAssignableFrom(clazz)) {
                hooks.addAll(XposedBridge.hookAllMethods(clazz, "onActivityResult", object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (closed || !pickerPending || param.thisObject !== activity.get() || param.args.getOrNull(0) != REQUEST_CODE) return
                        pickerPending = false
                        if (param.args.getOrNull(1) == Activity.RESULT_OK) {
                            val uri = (param.args.getOrNull(2) as? Intent)?.data
                            if (uri != null) main.post { if (!closed) runCatching { prepare(uri) }.onFailure { fail("无法开始转换：${it.message.orEmpty()}") } }
                            else fail("文件选择器未返回可读取的文件")
                        } else cancel()
                    }
                }))
                clazz = clazz.superclass
            }
            hooks.addAll(XposedBridge.hookAllMethods(Activity::class.java, "onDestroy", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) { if (param.thisObject === activity.get()) cancel() }
            }))
            val intent = pickerIntent(Intent.ACTION_OPEN_DOCUMENT)
            // Prefer the system DocumentsUI when available, but keep the unpinned system resolver path.
            for (pkg in listOf("com.google.android.documentsui", "com.android.documentsui")) {
                if (owner.packageManager.queryIntentActivities(Intent(intent).setPackage(pkg), 0).isNotEmpty()) {
                    intent.setPackage(pkg); break
                }
            }
            try {
                owner.startActivityForResult(intent, REQUEST_CODE)
            } catch (openError: Exception) {
                ShortcutDiagnostics.error("picker.open-document", openError)
                try {
                    val fallback = Intent.createChooser(
                        pickerIntent(Intent.ACTION_GET_CONTENT), "选择 MP3 / MP4 文件"
                    )
                    owner.startActivityForResult(fallback, REQUEST_CODE)
                } catch (fallbackError: Exception) {
                    ShortcutDiagnostics.error("picker.chooser", fallbackError)
                    fail("无法打开系统文件选择器（文档选择和通用选择均失败）")
                }
            }
        } catch (error: Throwable) { fail("无法打开文件选择器：${error.message.orEmpty()}") }
    }

    private fun pickerIntent(action: String) = Intent(action).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "*/*"
        putExtra(Intent.EXTRA_MIME_TYPES, AudioTransformInputReader.pickerMimes.toTypedArray())
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // Temporary read permission only. Never retain a document grant after this operation.
    }

    private fun prepare(uri: Uri) {
        if (closed) return
        val owner = activity.get() ?: return cancel()
        if (!sameTarget()) return fail("当前聊天已变化或无法确认，请重新长按加号")
        val app = owner.applicationContext
        showProgress("正在读取文件并转换；完成后仍需点击发送")
        if (closed) return
        worker = Thread({
            var prepared: AudioTransformSegmentBatch? = null
            var workDir: File? = null
            var stage = "读取所选文件"
            try {
                checkCancelled()
                stage = "创建安全缓存"
                val dir = File(app.cacheDir, "audio_transform_shortcut/${System.nanoTime()}")
                check(dir.mkdirs()) { "无法创建缓存目录" }; workDir = dir
                stage = "读取文件名、MIME 与文件内容"
                val input = AudioTransformInputReader.copy(
                    app.contentResolver, uri, dir, MAX_INPUT_BYTES, ::checkCancelled
                )
                checkCancelled()
                stage = "验证音轨与时长"
                validateAudioTrack(input, input.extension.lowercase(java.util.Locale.ROOT))
                stage = "转换音频"
                prepared = AudioTransformSegmenter.prepare(
                    AudioTransformBridge(), input.absolutePath, dir, 60L,
                    cancelled = cancelled, onProgress = { text -> main.post { if (!closed) dialog?.setMessage(text) } }
                )
                checkCancelled()
                val ready = checkNotNull(prepared)
                require(ready.segments.size <= 10) { "音频过长，最多支持 10 段、10 分钟" }
                main.post {
                    worker = null
                    if (closed) { ready.close(); dir.deleteRecursively() } else {
                        batch = ready
                        // PCM/input deleted after preparing; keep only SILK until send/cancel.
                        input.delete()
                        runCatching { showConfirmation(dir) }.onFailure { fail("无法显示发送确认：${it.message.orEmpty()}") }
                    }
                }
                prepared = null; workDir = null // ownership handed to main callback
            } catch (error: Throwable) {
                main.post { worker = null; if (!closed) fail("$stage 失败：${error.message ?: "未知错误"}") }
            } finally { prepared?.close(); workDir?.deleteRecursively() }
        }, "WeiLan-AudioShortcut-Prepare").also { it.start() }
    }

    private fun validateAudioTrack(input: File, extension: String) {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(input.absolutePath)
            val tracks = (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
            val audio = tracks.firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
            require(audio != null) { if (extension == "mp4") "MP4 视频没有音轨，无法转换为语音" else "文件没有可解码音轨" }
            require(audio.containsKey(MediaFormat.KEY_DURATION)) { "无法确认音频长度，已停止转换" }
            val duration = audio.getLong(MediaFormat.KEY_DURATION)
            require(duration in 1L..600_000_000L) { "音频时长必须大于 0 且不超过 10 分钟" }
        } finally { extractor.release() }
    }

    private var outputDir: File? = null

    private fun showProgress(message: String) {
        val owner = activity.get() ?: return cancel()
        dialog?.setOnDismissListener(null); dialog?.dismiss()
        dialog = AlertDialog.Builder(owner).setTitle("文件转原生语音")
            .setMessage(message).setNegativeButton("取消") { _, _ -> cancel() }
            .setOnCancelListener { cancel() }.create().also { it.show() }
    }

    private fun showConfirmation(dir: File) {
        outputDir = dir
        val owner = activity.get() ?: return cancel()
        val ready = batch ?: return cancel()
        if (!isSameChat()) return fail("当前聊天或窗口焦点已变化，已取消转换结果")
        dialog?.setOnDismissListener(null); dialog?.dismiss()
        val seconds = ready.segments.sumOf { it.durationMillis.toLong() } / 1000.0
        dialog = AlertDialog.Builder(owner).setTitle("确认发送原生语音")
            .setMessage("文件转换已完成，共 %.1f 秒 / %d 段（每段不超过 60 秒）。\n\n发送到：%s\n账号：%s\n\n仅发送原生语音消息；不会发送文件或视频。".format(seconds, ready.segments.size, target.title, target.talker))
            .setPositiveButton("发送到当前聊天", null)
            .setNegativeButton("取消") { _, _ -> cancel() }
            .setOnCancelListener { cancel() }.create().also { confirmation ->
                confirmation.show()
                confirmation.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    if (!closed && !sending) {
                        if (!isSameChat()) fail("当前聊天已变化或无法确认，请重新长按加号") else {
                            sending = true
                            confirmation.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                            confirmation.setMessage("正在发送 0/${ready.segments.size} 段；取消仅停止未发送部分")
                            sendNext(0)
                        }
                    }
                }
            }
    }

    private fun sameTarget(): Boolean {
        val owner = activity.get() ?: return false
        val view = footer.get() ?: return false
        return runCatching {
            AudioTransformShortcutTarget.capture(owner, view, requireFocus = false)?.talker == target.talker
        }.getOrDefault(false)
    }

    private fun isSameChat(): Boolean = !closed && sameTarget() &&
        dialog?.isShowing == true && dialog?.window?.decorView?.hasWindowFocus() == true

    private fun sendNext(index: Int) {
        if (closed || !sending) return
        val ready = batch ?: return cancel()
        if (!isSameChat()) return fail("聊天已切换，停止发送；已发送 $sentCount/${ready.segments.size} 段")
        val segment = ready.segments[index]
        // Already converted SILK <=60s. The native API commits on main itself; checking and
        // invoking in the same main callback prevents a queued navigation/target switch race.
        val ok = runCatching {
            WeChatApis.media()?.voices()?.send(target.talker, segment.file.absolutePath, segment.durationMillis) == true
        }.getOrDefault(false)
        if (!ok) return fail("发送失败；已发送 $sentCount/${ready.segments.size} 段，不会自动重试")
        sentCount++
        if (sentCount == ready.segments.size) {
            toast("已发送 $sentCount 段原生语音到 ${target.title}"); cancel()
        } else {
            dialog?.setMessage("已发送 $sentCount/${ready.segments.size} 段；取消仅停止未发送部分")
            main.postDelayed({ sendNext(index + 1) }, 500L)
        }
    }

    private fun checkCancelled() {
        if (cancelled.get() || Thread.currentThread().isInterrupted) throw AudioTransformCancelledException()
    }

    private fun fail(message: String) { toast(message); cancel() }
    private fun toast(message: String) {
        activity.get()?.takeUnless { it.isDestroyed || it.isFinishing }?.let {
            Toast.makeText(it, message, Toast.LENGTH_LONG).show()
        }
    }

    fun cancel() {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { cancel() }; return }
        if (closed) return
        closed = true
        cancelled.set(true); worker?.interrupt()
        // Keep the ready-result callback queued: it owns cleanup if cancellation won the race.
        dialog?.setOnDismissListener(null); dialog?.dismiss(); dialog = null
        batch?.close(); batch = null
        outputDir?.deleteRecursively(); outputDir = null
        hooks.forEach { handle -> runCatching { handle.unhook() } }
        hooks.clear()
        onClosed(this)
    }

    companion object {
        private const val REQUEST_CODE = 0x6B81 // exclusive to this shortcut, not settings picker
        private const val MAX_INPUT_BYTES = 100L * 1024L * 1024L
    }
}
