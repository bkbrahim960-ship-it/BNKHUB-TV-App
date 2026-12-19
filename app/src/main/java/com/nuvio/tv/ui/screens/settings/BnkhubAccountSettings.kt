@file:OptIn(ExperimentalTvMaterial3Api::class)

package com.nuvio.tv.ui.screens.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Sync
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.tv.material3.Button
import androidx.tv.material3.ButtonDefaults
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.Icon
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Text
import com.nuvio.tv.R
import com.nuvio.tv.core.bnkhub.account.BnkhubAccountManager
import com.nuvio.tv.core.bnkhub.account.BnkhubSignUpResult
import com.nuvio.tv.core.bnkhub.account.BnkhubSyncService
import com.nuvio.tv.ui.components.BrandWordmark
import com.nuvio.tv.ui.screens.account.AccountSignOutConfirmationDialog
import com.nuvio.tv.ui.screens.account.InputField
import com.nuvio.tv.ui.theme.NuvioTheme
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject

data class BnkhubAccountUiState(
    val isSignUpMode: Boolean = false,
    val email: String = "",
    val password: String = "",
    val username: String = "",
    val isLoading: Boolean = false,
    val error: String? = null,
    val message: String? = null
)

@HiltViewModel
class BnkhubAccountViewModel @Inject constructor(
    private val manager: BnkhubAccountManager,
    private val syncService: BnkhubSyncService
) : ViewModel() {
    val session = manager.session
    val lastSyncedAt = syncService.lastSyncedAt
    val isSyncing = syncService.isSyncing
    val isConfigured: Boolean = manager.isConfigured

    private val _ui = MutableStateFlow(BnkhubAccountUiState())
    val ui: StateFlow<BnkhubAccountUiState> = _ui.asStateFlow()

    fun setMode(signUp: Boolean) {
        _ui.update { it.copy(isSignUpMode = signUp, error = null, message = null) }
    }

    fun updateEmail(value: String) {
        _ui.update { it.copy(email = value, error = null) }
    }

    fun updatePassword(value: String) {
        _ui.update { it.copy(password = value, error = null) }
    }

    fun updateUsername(value: String) {
        _ui.update { it.copy(username = value, error = null) }
    }

    fun submit() {
        val state = _ui.value
        if (state.isLoading) return
        viewModelScope.launch {
            _ui.update { it.copy(isLoading = true, error = null, message = null) }
            if (state.isSignUpMode) {
                manager.signUp(state.email, state.password, state.username)
                    .onSuccess { result ->
                        when (result) {
                            is BnkhubSignUpResult.SignedIn -> {
                                syncService.pullNow()
                                _ui.value = BnkhubAccountUiState()
                            }
                            BnkhubSignUpResult.EmailConfirmationRequired -> {
                                _ui.update {
                                    it.copy(
                                        isLoading = false,
                                        isSignUpMode = false,
                                        password = "",
                                        message = "confirmation_required"
                                    )
                                }
                            }
                        }
                    }
                    .onFailure { err ->
                        _ui.update {
                            it.copy(
                                isLoading = false,
                                error = err.message ?: "Could not create account."
                            )
                        }
                    }
            } else {
                manager.signIn(state.email, state.password)
                    .onSuccess {
                        syncService.pullNow()
                        _ui.value = BnkhubAccountUiState()
                    }
                    .onFailure { err ->
                        _ui.update {
                            it.copy(
                                isLoading = false,
                                error = err.message ?: "Invalid email or password."
                            )
                        }
                    }
            }
        }
    }

    fun syncNow() {
        syncService.pullNow()
    }

    fun signOut() {
        viewModelScope.launch {
            manager.signOut()
            _ui.value = BnkhubAccountUiState()
        }
    }
}

@Composable
internal fun BnkhubAccountSettingsContent(
    initialFocusRequester: FocusRequester? = null
) {
    val viewModel: BnkhubAccountViewModel = hiltViewModel()
    val session by viewModel.session.collectAsStateWithLifecycle()
    val lastSyncedAt by viewModel.lastSyncedAt.collectAsStateWithLifecycle()
    val isSyncing by viewModel.isSyncing.collectAsStateWithLifecycle()
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val primaryFocus = initialFocusRequester ?: remember { FocusRequester() }
    var showSignOutConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(session == null) {
        runCatching { primaryFocus.requestFocus() }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 4.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            BrandWordmark(
                contentDescription = stringResource(R.string.app_name),
                modifier = Modifier.height(34.dp)
            )
            Column {
                Text(
                    text = stringResource(R.string.bnkhub_account_title),
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold,
                    color = NuvioTheme.colors.TextPrimary
                )
                Text(
                    text = stringResource(R.string.bnkhub_account_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = NuvioTheme.colors.TextSecondary
                )
            }
        }

        val current = session
        if (current != null) {
            val displayName = current.username?.takeIf { it.isNotBlank() }
                ?: current.email.substringBefore("@")
            val syncText = remember(lastSyncedAt, isSyncing) {
                when {
                    isSyncing -> null
                    lastSyncedAt > 0L -> SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
                        .format(Date(lastSyncedAt))
                    else -> ""
                }
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(NuvioTheme.colors.BackgroundCard)
                    .border(
                        width = 1.dp,
                        brush = Brush.linearGradient(
                            listOf(
                                Color(0xFFD927BC).copy(alpha = 0.55f),
                                NuvioTheme.colors.Border
                            )
                        ),
                        shape = RoundedCornerShape(18.dp)
                    )
                    .padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(52.dp)
                            .clip(CircleShape)
                            .background(
                                Brush.linearGradient(
                                    listOf(Color(0xFF9E188B), Color(0xFFD927BC))
                                )
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = displayName.take(1).uppercase(Locale.getDefault()),
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = Color.White
                        )
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = displayName,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = NuvioTheme.colors.TextPrimary
                        )
                        Text(
                            text = current.email,
                            style = MaterialTheme.typography.bodySmall,
                            color = NuvioTheme.colors.TextSecondary
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.CheckCircle,
                        contentDescription = null,
                        tint = Color(0xFF4ADE80),
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = when {
                            syncText == null -> stringResource(R.string.bnkhub_account_syncing)
                            syncText.isNotEmpty() -> stringResource(R.string.bnkhub_account_last_sync, syncText)
                            else -> stringResource(R.string.bnkhub_account_connected)
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = NuvioTheme.colors.TextSecondary
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(
                        onClick = viewModel::syncNow,
                        modifier = Modifier.focusRequester(primaryFocus),
                        enabled = !isSyncing,
                        colors = ButtonDefaults.colors(
                            containerColor = Color(0xFFD927BC),
                            contentColor = Color.White,
                            focusedContainerColor = Color(0xFFFF5CE1),
                            focusedContentColor = Color(0xFF0A030B)
                        )
                    ) {
                        Icon(
                            imageVector = Icons.Default.Sync,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.bnkhub_account_sync_now))
                    }

                    Button(
                        onClick = { showSignOutConfirm = true },
                        colors = ButtonDefaults.colors(
                            containerColor = NuvioTheme.colors.SurfaceVariant,
                            contentColor = NuvioTheme.colors.TextPrimary,
                            focusedContainerColor = Color(0xFF7F1D1D),
                            focusedContentColor = Color.White
                        )
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Logout,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.account_sign_out))
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(NuvioTheme.colors.BackgroundCard)
                    .border(
                        width = 1.dp,
                        color = NuvioTheme.colors.Border,
                        shape = RoundedCornerShape(18.dp)
                    )
                    .padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                if (!viewModel.isConfigured) {
                    Text(
                        text = stringResource(R.string.bnkhub_account_not_configured),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFFFBBF24)
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { viewModel.setMode(false) },
                        modifier = Modifier.focusRequester(primaryFocus),
                        colors = ButtonDefaults.colors(
                            containerColor = if (!ui.isSignUpMode) Color(0xFFD927BC) else NuvioTheme.colors.SurfaceVariant,
                            contentColor = if (!ui.isSignUpMode) Color.White else NuvioTheme.colors.TextSecondary,
                            focusedContainerColor = Color(0xFFFF5CE1),
                            focusedContentColor = Color(0xFF0A030B)
                        )
                    ) {
                        Text(stringResource(R.string.bnkhub_account_sign_in))
                    }
                    Button(
                        onClick = { viewModel.setMode(true) },
                        colors = ButtonDefaults.colors(
                            containerColor = if (ui.isSignUpMode) Color(0xFFD927BC) else NuvioTheme.colors.SurfaceVariant,
                            contentColor = if (ui.isSignUpMode) Color.White else NuvioTheme.colors.TextSecondary,
                            focusedContainerColor = Color(0xFFFF5CE1),
                            focusedContentColor = Color(0xFF0A030B)
                        )
                    ) {
                        Text(stringResource(R.string.bnkhub_account_create))
                    }
                }

                if (ui.isSignUpMode) {
                    InputField(
                        value = ui.username,
                        onValueChange = viewModel::updateUsername,
                        placeholder = stringResource(R.string.bnkhub_account_username_hint),
                        keyboardType = KeyboardType.Text,
                        imeAction = ImeAction.Next,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                InputField(
                    value = ui.email,
                    onValueChange = viewModel::updateEmail,
                    placeholder = stringResource(R.string.bnkhub_account_email_hint),
                    keyboardType = KeyboardType.Email,
                    imeAction = ImeAction.Next,
                    modifier = Modifier.fillMaxWidth()
                )

                InputField(
                    value = ui.password,
                    onValueChange = viewModel::updatePassword,
                    placeholder = stringResource(R.string.bnkhub_account_password_hint),
                    keyboardType = KeyboardType.Password,
                    isPassword = true,
                    imeAction = ImeAction.Done,
                    onImeAction = viewModel::submit,
                    modifier = Modifier.fillMaxWidth()
                )

                val errorText = ui.error
                if (!errorText.isNullOrBlank()) {
                    Text(
                        text = errorText,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFF87171)
                    )
                }

                if (ui.message == "confirmation_required") {
                    Text(
                        text = stringResource(R.string.bnkhub_account_verify_email),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF4ADE80)
                    )
                }

                Button(
                    onClick = viewModel::submit,
                    enabled = !ui.isLoading && viewModel.isConfigured,
                    colors = ButtonDefaults.colors(
                        containerColor = Color(0xFFD927BC),
                        contentColor = Color.White,
                        focusedContainerColor = Color(0xFFFF5CE1),
                        focusedContentColor = Color(0xFF0A030B)
                    )
                ) {
                    Text(
                        text = when {
                            ui.isLoading -> stringResource(R.string.bnkhub_account_loading)
                            ui.isSignUpMode -> stringResource(R.string.bnkhub_account_create)
                            else -> stringResource(R.string.bnkhub_account_sign_in)
                        }
                    )
                }

                Text(
                    text = stringResource(R.string.bnkhub_account_optional_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = NuvioTheme.colors.TextTertiary
                )
            }
        }
    }

    if (showSignOutConfirm) {
        AccountSignOutConfirmationDialog(
            onConfirm = {
                showSignOutConfirm = false
                viewModel.signOut()
            },
            onDismiss = { showSignOutConfirm = false }
        )
    }
}
