package com.example.hardware

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.example.diagnostics.EvaLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface NetworkStatusProvider {
    val isOnline: StateFlow<Boolean>
    fun refreshNow(): Boolean
}

/**
 * Advisory network monitor. Never used as a hard gate before Gemini requests;
 * defaults to `true` whenever connectivity cannot be determined.
 */
class AndroidNetworkMonitor(context: Context) : NetworkStatusProvider {
    private val connectivityManager =
        context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val _isOnline = MutableStateFlow(checkCurrentlyOnline())
    override val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

    private var registered = false

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            updateState()
        }

        override fun onLost(network: Network) {
            updateState()
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            updateState()
        }
    }

    fun start() {
        val cm = connectivityManager ?: return
        if (registered) return
        runCatching {
            val request = NetworkRequest.Builder()
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                .build()
            cm.registerNetworkCallback(request, callback)
            registered = true
            updateState()
        }.onFailure { err ->
            EvaLogger.warn("NET", "register_callback_failed", throwable = err)
        }
    }

    fun stop() {
        val cm = connectivityManager ?: return
        if (!registered) return
        runCatching {
            cm.unregisterNetworkCallback(callback)
        }
        registered = false
    }

    override fun refreshNow(): Boolean {
        val online = checkCurrentlyOnline()
        if (_isOnline.value != online) {
            EvaLogger.info("NET", "connectivity_changed", "online" to online)
        }
        _isOnline.value = online
        return online
    }

    private fun updateState() {
        val online = checkCurrentlyOnline()
        if (_isOnline.value != online) {
            EvaLogger.info("NET", "connectivity_changed", "online" to online)
            _isOnline.value = online
        }
    }

    private fun checkCurrentlyOnline(): Boolean {
        val cm = connectivityManager ?: return true
        return runCatching {
            val active = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(active) ?: return true
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }.getOrElse { err ->
            EvaLogger.warn("NET", "connectivity_check_inconclusive_defaulting_true", throwable = err)
            true
        }
    }
}
