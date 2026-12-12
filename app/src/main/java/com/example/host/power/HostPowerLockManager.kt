package com.example.host.power

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import com.exammaker.engine.model.ExamStatus
import com.exammaker.engine.readiness.PowerLockPolicy

data class PowerLockState(
  val wakeLockHeld: Boolean = false,
  val wifiLockHeld: Boolean = false,
)

/**
 * Manages a CPU partial wake lock and a Wi-Fi lock strictly while the server is running AND
 * an exam is ACTIVE (handover Section 4.1). Releases both locks unconditionally when the exam
 * pauses/ends, the server stops, or the foreground service is destroyed.
 */
class HostPowerLockManager(context: Context) {
  private val appContext = context.applicationContext
  private var wakeLock: PowerManager.WakeLock? = null
  private var wifiLock: WifiManager.WifiLock? = null

  @Synchronized
  fun syncForState(serverRunning: Boolean, examStatus: ExamStatus?): PowerLockState {
    val shouldHold = PowerLockPolicy.shouldHoldActiveExamLocks(
      serverRunning = serverRunning,
      examStatus = examStatus,
    )
    return if (shouldHold) {
      acquireAll()
    } else {
      releaseAll()
    }
  }

  @Synchronized
  fun acquireAll(): PowerLockState {
    ensureLocksCreated()
    try {
      val wl = wakeLock
      if (wl != null && !wl.isHeld) {
        wl.acquire(MAX_WAKELOCK_DURATION_MS)
        Log.i(TAG, "Acquired CPU PARTIAL_WAKE_LOCK for active exam.")
      }
    } catch (e: Exception) {
      Log.w(TAG, "Unable to acquire CPU wake lock: ${e.message}")
    }

    try {
      val wifi = wifiLock
      if (wifi != null && !wifi.isHeld) {
        wifi.acquire()
        Log.i(TAG, "Acquired Wi-Fi lock for active exam.")
      }
    } catch (e: Exception) {
      Log.w(TAG, "Unable to acquire Wi-Fi lock: ${e.message}")
    }

    return currentState()
  }

  @Synchronized
  fun releaseAll(): PowerLockState {
    try {
      val wl = wakeLock
      if (wl != null && wl.isHeld) {
        wl.release()
        Log.i(TAG, "Released CPU PARTIAL_WAKE_LOCK.")
      }
    } catch (e: Exception) {
      Log.w(TAG, "Error releasing CPU wake lock: ${e.message}")
    }

    try {
      val wifi = wifiLock
      if (wifi != null && wifi.isHeld) {
        wifi.release()
        Log.i(TAG, "Released Wi-Fi lock.")
      }
    } catch (e: Exception) {
      Log.w(TAG, "Error releasing Wi-Fi lock: ${e.message}")
    }

    return currentState()
  }

  @Synchronized
  fun currentState(): PowerLockState {
    return PowerLockState(
      wakeLockHeld = wakeLock?.isHeld == true,
      wifiLockHeld = wifiLock?.isHeld == true,
    )
  }

  private fun ensureLocksCreated() {
    if (wakeLock == null) {
      val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
      wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG)?.apply {
        setReferenceCounted(false)
      }
    }
    if (wifiLock == null) {
      val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
      @Suppress("DEPRECATION")
      val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
      } else {
        WifiManager.WIFI_MODE_FULL_HIGH_PERF
      }
      wifiLock = wm?.createWifiLock(mode, WIFILOCK_TAG)?.apply {
        setReferenceCounted(false)
      }
    }
  }

  companion object {
    private const val TAG = "HostPowerLockManager"
    const val WAKELOCK_TAG = "exammaker:host_exam_wakelock"
    const val WIFILOCK_TAG = "exammaker:host_exam_wifilock"
    // Safety ceiling so a crash or abnormal lifecycle cannot hold a wake lock forever.
    const val MAX_WAKELOCK_DURATION_MS = 6L * 60L * 60L * 1000L
  }
}
