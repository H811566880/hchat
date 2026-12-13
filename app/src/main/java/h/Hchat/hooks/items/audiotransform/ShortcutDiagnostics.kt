package h.Hchat.hooks.items.audiotransform

import h.Hchat.utils.HLog

/** Local stage-only diagnostics: never log talkers, titles, URIs or paths. */
internal object ShortcutDiagnostics {
    fun error(stage: String, error: Throwable? = null) {
        HLog.e("AudioShortcut[$stage]" + (error?.let { ":${it.javaClass.simpleName}" } ?: ""), error)
    }
}
