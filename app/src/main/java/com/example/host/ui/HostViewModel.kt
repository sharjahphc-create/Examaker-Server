package com.example.host.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.host.network.LocalNetworkMonitor
import com.example.host.service.HostController
import com.example.host.service.HostRuntimeState
import com.example.host.service.ServerStatusSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

data class HostUiState(
  val runtimeState: HostRuntimeState = HostRuntimeState.STOPPED,
  val address: String? = null,
  val port: Int = 8080,
  val uptimeFormatted: String = "00:00:00",
  val isDebugBuild: Boolean = true,
  val errorMessage: String? = null,
  val helloProbeResult: String? = null,
  val isProbingHello: Boolean = false,
)

class HostViewModel(application: Application) : AndroidViewModel(application) {
  private val nowTickMs = MutableStateFlow(System.currentTimeMillis())
  private val detectedLanIp = MutableStateFlow(LocalNetworkMonitor.resolveLocalLanIpv4Address(application))
  private val helloProbeResult = MutableStateFlow<String?>(null)
  private val isProbingHello = MutableStateFlow(false)

  val uiState: StateFlow<HostUiState> = combine(
    HostController.status,
    nowTickMs,
    detectedLanIp,
    helloProbeResult,
    isProbingHello,
  ) { snapshot, nowMs, fallbackIp, probe, probing ->
    buildUiState(snapshot, nowMs, fallbackIp, probe, probing)
  }.stateIn(
    scope = viewModelScope,
    started = SharingStarted.WhileSubscribed(5_000L),
    initialValue = buildUiState(
      snapshot = HostController.status.value,
      nowMs = System.currentTimeMillis(),
      fallbackIp = detectedLanIp.value,
      probe = null,
      probing = false,
    ),
  )

  init {
    HostController.initialize(application)
    viewModelScope.launch {
      while (isActive) {
        nowTickMs.value = System.currentTimeMillis()
        detectedLanIp.value = LocalNetworkMonitor.resolveLocalLanIpv4Address(getApplication())
        delay(1_000L)
      }
    }
  }

  fun onStartServerClicked() {
    helloProbeResult.value = null
    HostController.startServerFromUi(getApplication())
  }

  fun onStopServerClicked() {
    helloProbeResult.value = null
    HostController.stopServerFromUi(getApplication())
  }

  fun refreshAddress() {
    detectedLanIp.value = LocalNetworkMonitor.resolveLocalLanIpv4Address(getApplication())
  }

  fun probeLocalHello() {
    val current = uiState.value
    if (current.runtimeState != HostRuntimeState.RUNNING) return
    viewModelScope.launch {
      isProbingHello.value = true
      val targetHost = current.address ?: "127.0.0.1"
      val result = withContext(Dispatchers.IO) {
        try {
          val url = URL("http://$targetHost:${current.port}/v1/hello")
          val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 1500
            readTimeout = 1500
          }
          val code = conn.responseCode
          val body = conn.inputStream.bufferedReader().use { it.readText() }
          conn.disconnect()
          "HTTP $code ($targetHost): $body"
        } catch (e: Exception) {
          "Probe failed ($targetHost): ${e.message ?: e.javaClass.simpleName}"
        }
      }
      helloProbeResult.value = result
      isProbingHello.value = false
    }
  }

  private fun buildUiState(
    snapshot: ServerStatusSnapshot,
    nowMs: Long,
    fallbackIp: String?,
    probe: String?,
    probing: Boolean,
  ): HostUiState {
    val uptimeMs = if (snapshot.state == HostRuntimeState.RUNNING && snapshot.startedAtMs != null) {
      (nowMs - snapshot.startedAtMs).coerceAtLeast(0L)
    } else {
      0L
    }
    return HostUiState(
      runtimeState = snapshot.state,
      address = snapshot.address ?: fallbackIp,
      port = snapshot.port,
      uptimeFormatted = formatDuration(uptimeMs),
      isDebugBuild = snapshot.isDebugBuild,
      errorMessage = snapshot.errorMessage,
      helloProbeResult = probe,
      isProbingHello = probing,
    )
  }

  private fun formatDuration(ms: Long): String {
    val totalSeconds = ms / 1000L
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return "%02d:%02d:%02d".format(hours, minutes, seconds)
  }
}
