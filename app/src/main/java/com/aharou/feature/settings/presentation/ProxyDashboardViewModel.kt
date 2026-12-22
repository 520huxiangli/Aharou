package com.aharou.feature.settings.presentation

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aharou.R
import com.aharou.feature.proxy.ProxyController
import com.aharou.feature.proxy.ProxyProfileStore
import com.aharou.feature.proxy.ProxyScope
import com.aharou.feature.proxy.ProxyYaml
import com.aharou.feature.proxy.RoutingMode
import com.aharou.feature.proxy.VpnPhase
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
class ProxyDashboardViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val store: ProxyProfileStore,
    private val controller: ProxyController
) : ViewModel() {
    val prefs = store.prefs
    val status = controller.status
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()
    private val _message = MutableStateFlow<Int?>(null)
    val message = _message.asStateFlow()
    private val _testing = MutableStateFlow<String?>(null)
    val testing = _testing.asStateFlow()

    init {
        change(failure = R.string.proxy_dash_load_error) { store.snapshot() }
    }

    fun consumeMessage() { _message.value = null }

    fun importFile(name: String, uri: Uri) = change(
        failure = R.string.proxy_dash_import_error,
        success = R.string.proxy_dash_added
    ) {
        val bytes = withContext(Dispatchers.IO) {
            require(uri.scheme == ContentResolver.SCHEME_CONTENT)
            requireNotNull(context.contentResolver.openInputStream(uri)).use { stream ->
                val output = ByteArrayOutputStream()
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    require(output.size() + count <= ProxyYaml.MAX_BYTES)
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            }
        }
        store.importYaml(name, bytes)
    }

    fun subscribe(name: String, url: String) = change(
        failure = R.string.proxy_dash_subscribe_error,
        success = R.string.proxy_dash_added
    ) { store.subscribe(name, url) }

    fun refresh(id: String) = change(
        failure = R.string.proxy_dash_subscribe_error,
        success = R.string.proxy_dash_refreshed
    ) { store.refresh(id) }

    fun setInterval(id: String, hours: Int) = change { store.setInterval(id, hours) }
    fun remove(id: String) = change { store.remove(id) }
    fun activate(id: String) = change { store.activate(id) }
    fun setScope(scope: ProxyScope) = change { store.setScope(scope) }
    fun setMode(mode: RoutingMode) = change { store.setMode(mode) }
    fun setSort(sort: com.aharou.feature.proxy.NodeSort) = change { store.setSort(sort) }
    fun select(profileId: String, group: String, node: String) = change {
        check(store.prefs.value.activeId == profileId)
        store.select(group, node)
    }

    fun connect() = change(failure = R.string.proxy_dash_connect_error) { controller.connect() }

    fun disconnect() {
        viewModelScope.launch {
            try {
                controller.disconnect()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _message.value = R.string.proxy_dash_disconnect_error
            }
        }
    }

    fun testAll(profileId: String) = change(failure = R.string.proxy_dash_test_error) {
        val current = status.value
        if (current.phase != VpnPhase.CONNECTED || current.profileId != profileId) error("NOT_CONNECTED")
        controller.testAllDelays(prefs.value.active?.nodes.orEmpty())
    }

    fun healthCheck() = change(failure = R.string.proxy_dash_health_error) { controller.healthCheck() }

    fun testDelay(profileId: String, node: String) {
        val connection = status.value
        if (connection.phase != VpnPhase.CONNECTED || connection.profileId != profileId ||
            !_testing.compareAndSet(null, node)
        ) return
        viewModelScope.launch {
            try {
                controller.testDelay(node)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _message.value = R.string.proxy_dash_test_error
            } finally {
                _testing.value = null
            }
        }
    }

    private fun change(
        @StringRes failure: Int = R.string.proxy_dash_change_error,
        @StringRes success: Int? = null,
        action: suspend () -> Unit
    ) {
        if (!_busy.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                action()
                _message.value = success
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _message.value = failure
            } finally {
                _busy.value = false
            }
        }
    }
}
