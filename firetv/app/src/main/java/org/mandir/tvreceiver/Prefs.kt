package org.mandir.tvreceiver

import android.content.Context

/** Settings stored on the TV. */
class Prefs(context: Context) {
    private val sp = context.applicationContext.getSharedPreferences("mandirtv", Context.MODE_PRIVATE)

    /** "ndi" (default) or "rtsp" (backup: the MediaMTX relay). */
    var receiveMode: String
        get() = sp.getString(KEY_MODE, MODE_NDI) ?: MODE_NDI
        set(value) = sp.edit().putString(KEY_MODE, value).apply()

    val useNdi: Boolean get() = receiveMode != MODE_RTSP

    /** Part of the NDI source name to play, e.g. "ATEM Program". */
    var ndiSource: String
        get() = sp.getString(KEY_NDI_SOURCE, DEFAULT_NDI_SOURCE) ?: DEFAULT_NDI_SOURCE
        set(value) = sp.edit().putString(KEY_NDI_SOURCE, value).apply()

    /**
     * Program PC / Mac address. RTSP plays from it; NDI uses its IP to find
     * sources on another subnet or VLAN (optional for NDI).
     */
    var streamUrl: String
        get() = sp.getString(KEY_URL, "") ?: ""
        set(value) = sp.edit().putString(KEY_URL, value).apply()

    /** Enough is set up to play something. */
    val isConfigured: Boolean get() = useNdi || streamUrl.isNotBlank()

    var startOnBoot: Boolean
        get() = sp.getBoolean(KEY_BOOT, true)
        set(value) = sp.edit().putBoolean(KEY_BOOT, value).apply()

    var reopenOnWake: Boolean
        get() = sp.getBoolean(KEY_WAKE, true)
        set(value) = sp.edit().putBoolean(KEY_WAKE, value).apply()

    /** Set automatically when HLS worked and RTSP did not on this TV. */
    var preferHls: Boolean
        get() = sp.getBoolean(KEY_PREFER_HLS, false)
        set(value) {
            if (value != preferHls) sp.edit().putBoolean(KEY_PREFER_HLS, value).apply()
        }

    /** "NDI", "RTSP" or "HLS": what the feed last played over. Shown in settings. */
    var lastMode: String
        get() = sp.getString(KEY_LAST_MODE, "") ?: ""
        set(value) {
            if (value != lastMode) sp.edit().putString(KEY_LAST_MODE, value).apply()
        }

    /** Last reason RTSP failed, shown in settings to help diagnose. */
    var lastRtspError: String
        get() = sp.getString(KEY_LAST_RTSP_ERROR, "") ?: ""
        set(value) = sp.edit().putString(KEY_LAST_RTSP_ERROR, value).apply()

    var lastVersionCode: Int
        get() = sp.getInt(KEY_LAST_VERSION, 0)
        set(value) = sp.edit().putInt(KEY_LAST_VERSION, value).apply()

    companion object {
        const val MODE_NDI = "ndi"
        const val MODE_RTSP = "rtsp"
        const val DEFAULT_NDI_SOURCE = "ATEM Program"

        private const val KEY_MODE = "receive_mode"
        private const val KEY_NDI_SOURCE = "ndi_source"
        private const val KEY_URL = "stream_url"
        private const val KEY_BOOT = "start_on_boot"
        private const val KEY_WAKE = "reopen_on_wake"
        private const val KEY_PREFER_HLS = "prefer_hls"
        private const val KEY_LAST_MODE = "last_mode"
        private const val KEY_LAST_VERSION = "last_version_code"
        private const val KEY_LAST_RTSP_ERROR = "last_rtsp_error"
    }
}
