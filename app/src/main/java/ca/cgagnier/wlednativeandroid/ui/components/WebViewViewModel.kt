package ca.cgagnier.wlednativeandroid.ui.components

import android.content.Context
import android.net.Uri
import android.util.Log
import android.webkit.ValueCallback
import android.webkit.WebView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import ca.cgagnier.wlednativeandroid.WebViewHolder
import ca.cgagnier.wlednativeandroid.model.Device
import ca.cgagnier.wlednativeandroid.service.ble.BLE_BRIDGE_NAME
import ca.cgagnier.wlednativeandroid.service.ble.BLE_BRIDGE_ORIGIN_RULE
import ca.cgagnier.wlednativeandroid.service.ble.BLE_BRIDGE_SCRIPT
import ca.cgagnier.wlednativeandroid.service.ble.BLE_UPDATES_REQUEST
import ca.cgagnier.wlednativeandroid.service.ble.BlePageBridge
import ca.cgagnier.wlednativeandroid.service.ble.BlePageLoader
import ca.cgagnier.wlednativeandroid.service.ble.blePageUrl
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

class WebViewViewModel(private val webViewHolder: WebViewHolder) : ViewModel() {
    constructor(context: Context) : this(WebViewHolder(context))

    fun webView(): StateFlow<WebView> = webViewHolder.webViewFlow

    val backQueue = ArrayDeque<String>(5)
    var displayedDevice: Device? = null
    var pendingDownload: PendingDownload? by mutableStateOf(null)
    var downloadFolder: DownloadFolder? by mutableStateOf(null)
        private set
    var downloadFeedback: DownloadFeedback? by mutableStateOf(null)
        private set

    /** The address loaded for [displayedDevice]: Wi-Fi, or [blePageUrl] over BLE ([rememberDevicePageUrl]). */
    var displayedPageUrl: String? = null

    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var folderJob: Job? = null

    /** Answers the BLE page's POSTs ([BlePageBridge]) for the device shown now; set by [DeviceWebView]. */
    @Volatile
    var blePageLoader: BlePageLoader? = null
    private val bleBridge = BlePageBridge()
    private var bleUpdates: Job? = null

    /**
     * Gives pages loaded over BLE (only those: [BLE_BRIDGE_ORIGIN_RULE]) the [BLE_BRIDGE_SCRIPT] and its message
     * channel. Once per web view. Without support in the phone's web view, the page's POSTs over BLE get 405.
     */
    fun addBleBridge(webView: WebView) {
        val supported = WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
        if (!supported) {
            Log.w(TAG, "This web view can't send the page's POSTs over BLE")
            return
        }
        val origins = setOf(BLE_BRIDGE_ORIGIN_RULE)
        WebViewCompat.addWebMessageListener(webView, BLE_BRIDGE_NAME, origins) { _, message, _, _, reply ->
            val text = message.data ?: return@addWebMessageListener
            if (text == BLE_UPDATES_REQUEST) {
                bleUpdates?.cancel() // Of the page shown before
                bleUpdates = viewModelScope.launch {
                    bleBridge.updates(blePageLoader).collect { reply.postMessage(it) }
                }
                return@addWebMessageListener
            }
            // Called on the UI thread: the answer over BLE is waited for in a coroutine, and replied on the UI thread
            viewModelScope.launch {
                val answer = bleBridge.answer(text, blePageLoader) { progress ->
                    viewModelScope.launch { reply.postMessage(progress) }
                }
                Log.d(TAG, "BLE POST ${answer.path}: ${answer.status}, ${answer.size} B")
                reply.postMessage(answer.text)
            }
        }
        WebViewCompat.addDocumentStartJavaScript(webView, BLE_BRIDGE_SCRIPT, origins)
    }

    var firstLoad: Boolean
        get() {
            return webViewHolder.firstLoad
        }
        set(isFirstLoad) {
            webViewHolder.firstLoad = isFirstLoad
        }

    fun onStartFileUpload(callback: ValueCallback<Array<Uri>>) {
        filePathCallback?.onReceiveValue(null)
        filePathCallback = callback
    }

    fun onReceiveFileUploadResult(uris: Array<Uri>?) {
        filePathCallback?.onReceiveValue(uris)
        filePathCallback = null
    }

    fun updateDownloadFolder(load: suspend () -> DownloadFolder) {
        folderJob?.cancel()
        folderJob = viewModelScope.launch { downloadFolder = load() }
    }

    fun resetDownloadFolder(clear: suspend () -> Unit) {
        folderJob?.cancel()
        downloadFolder = DownloadFolder()
        folderJob = viewModelScope.launch { clear() }
    }

    fun startDownload(fileName: String, execute: suspend () -> DownloadFeedback) {
        pendingDownload = null
        downloadFeedback = DownloadFeedback.InProgress(fileName)
        viewModelScope.launch {
            val result = execute()
            if (result is DownloadFeedback.Failed && result.folderPermissionRevoked) {
                downloadFolder = DownloadFolder()
            }
            downloadFeedback = result
        }
    }

    fun dismissDownloadFeedback() {
        downloadFeedback = null
    }

    override fun onCleared() {
        super.onCleared()
        onReceiveFileUploadResult(null)
    }

    private companion object {
        const val TAG = "WebViewViewModel"
    }

    class Factory(private val context: Context) : ViewModelProvider.Factory {
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            if (modelClass.isAssignableFrom(WebViewViewModel::class.java)) {
                @Suppress("UNCHECKED_CAST")
                return WebViewViewModel(context) as T
            }
            throw IllegalArgumentException("Unknown ViewModel class")
        }
    }
}
