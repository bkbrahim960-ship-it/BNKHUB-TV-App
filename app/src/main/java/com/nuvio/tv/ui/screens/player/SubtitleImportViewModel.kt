package com.nuvio.tv.ui.screens.player

import android.content.Context
import android.graphics.Bitmap
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.nuvio.tv.R
import com.nuvio.tv.core.player.ImportedSubtitles
import com.nuvio.tv.core.qr.QrCodeGenerator
import com.nuvio.tv.core.server.DeviceIpAddress
import com.nuvio.tv.core.server.FileUploadPage
import com.nuvio.tv.core.server.SubtitleFontUploadServer
import com.nuvio.tv.core.util.readAppLogoBytes
import com.nuvio.tv.core.util.withAppLocale
import com.nuvio.tv.domain.model.Subtitle
import com.nuvio.tv.ui.screens.addon.QrCodeOverlay
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject

data class SubtitleImportState(
    val isActive: Boolean = false,
    val qrCodeBitmap: Bitmap? = null,
    val serverUrl: String? = null,
    val error: String? = null,
    /** The file that just arrived, until the player has taken it. */
    val imported: Subtitle? = null
)

/** Receives a subtitle file from a phone on the same network, since most TVs have no file picker. */
@HiltViewModel
class SubtitleImportViewModel @Inject constructor(
    @ApplicationContext private val context: Context
) : ViewModel() {

    private val logoBytes: ByteArray? by lazy { context.readAppLogoBytes() }
    private val mutableState = MutableStateFlow(SubtitleImportState())
    val state: StateFlow<SubtitleImportState> = mutableState.asStateFlow()
    private var server: SubtitleFontUploadServer? = null

    /** [itemId] is the movie or episode the file is for. */
    fun start(itemId: String) {
        stopServer()
        val ip = DeviceIpAddress.get(context) ?: return showError(R.string.error_network_required)
        val sourceName = context.withAppLocale().getString(R.string.subtitle_import_source)
        val started = SubtitleFontUploadServer.startOnAvailablePort(
            context = context,
            onFontUploaded = { name, bytes ->
                val imported = runCatching {
                    ImportedSubtitles.get(context).import(itemId, name, bytes, sourceName)
                }.getOrNull()
                if (imported != null) finish(imported)
                imported != null
            },
            logoProvider = { logoBytes },
            page = FileUploadPage.Subtitle
        ) ?: return showError(R.string.error_server_ports_unavailable)
        server = started
        val url = "http://$ip:${started.listeningPort}"
        mutableState.value = SubtitleImportState(
            isActive = true,
            qrCodeBitmap = QrCodeGenerator.generate(url, 512),
            serverUrl = url
        )
    }

    fun stop() {
        stopServer()
        mutableState.value = SubtitleImportState()
    }

    private fun finish(subtitle: Subtitle) {
        viewModelScope.launch {
            // Lets the phone receive the answer before the server goes away.
            delay(CLOSE_DELAY_MS)
            stopServer()
            mutableState.value = SubtitleImportState(imported = subtitle)
        }
    }

    private fun showError(@StringRes message: Int) {
        mutableState.value = SubtitleImportState(isActive = true, error = context.withAppLocale().getString(message))
    }

    private fun stopServer() {
        server?.stop()
        server = null
    }

    override fun onCleared() {
        stopServer()
        super.onCleared()
    }

    private companion object {
        const val CLOSE_DELAY_MS = 1_000L
    }
}

/** QR code to send a file, shown over the player while the import is waiting for one. */
@Composable
internal fun SubtitleImportHost(viewModel: SubtitleImportViewModel, onImported: (Subtitle) -> Unit) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(state.imported) {
        val imported = state.imported ?: return@LaunchedEffect
        viewModel.stop()
        onImported(imported)
    }
    if (!state.isActive) return
    Dialog(
        onDismissRequest = viewModel::stop,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        QrCodeOverlay(
            qrBitmap = state.qrCodeBitmap,
            serverUrl = state.serverUrl,
            instruction = state.error ?: stringResource(R.string.subtitle_import_qr),
            onClose = viewModel::stop
        )
    }
}
