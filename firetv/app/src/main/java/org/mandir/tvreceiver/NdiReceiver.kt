package org.mandir.tvreceiver

import android.content.Context
import android.net.nsd.NsdManager
import android.net.wifi.WifiManager
import android.util.Log
import android.view.Surface

/**
 * Receives an NDI source (e.g. "MAC-NAME (ATEM Program)" from Playback Player)
 * and shows it on a Surface, with sound. The work is done in native code
 * (ndi_receiver.cpp) with the NDI SDK for Android.
 */
object NdiReceiver {
    private const val TAG = "MandirTV"

    // Android's mDNS service must be running for NDI to find sources: holding the
    // NsdManager starts it. A multicast lock lets discovery work over Wi-Fi too.
    private var nsd: NsdManager? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private var loaded = false

    /** Loads the libraries and starts NDI. False if this TV can't run NDI. */
    fun init(context: Context): Boolean {
        if (!loaded) {
            try {
                System.loadLibrary("c++_shared")
                System.loadLibrary("ndi")
                System.loadLibrary("hpccndi")
                loaded = true
            } catch (e: Throwable) {
                Log.e(TAG, "Could not load NDI", e)
                return false
            }
        }
        val app = context.applicationContext
        if (nsd == null) nsd = app.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (multicastLock == null) {
            try {
                val wifi = app.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                multicastLock = wifi?.createMulticastLock("hpcc-ndi")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (e: Exception) {
                Log.w(TAG, "No multicast lock", e)
            }
        }
        return nativeInit()
    }

    fun version(): String = if (loaded) nativeVersion() else ""

    /**
     * Starts receiving the first source whose name contains [sourcePattern].
     * [extraIps] (comma-separated) helps find sources on another subnet/VLAN.
     */
    fun start(surface: Surface, sourcePattern: String, extraIps: String) {
        if (loaded) nativeStart(surface, sourcePattern, extraIps)
    }

    fun stop() {
        if (loaded) nativeStop()
    }

    /** Current numbers, e.g. stats()["fps"]. Empty when not running. */
    fun stats(): Map<String, String> {
        if (!loaded) return emptyMap()
        return nativeStats().lineSequence()
            .mapNotNull { line -> line.split('=', limit = 2).takeIf { it.size == 2 }?.let { it[0] to it[1] } }
            .toMap()
    }

    @JvmStatic private external fun nativeInit(): Boolean
    @JvmStatic private external fun nativeVersion(): String
    @JvmStatic private external fun nativeStart(surface: Surface, pattern: String, extraIps: String)
    @JvmStatic private external fun nativeStop()
    @JvmStatic private external fun nativeStats(): String
}
