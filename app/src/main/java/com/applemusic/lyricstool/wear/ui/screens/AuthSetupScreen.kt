package com.applemusic.lyricstool.wear.ui.screens

import android.content.ActivityNotFoundException
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PhoneAndroid
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberTransformingLazyColumnState
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.Card
import androidx.wear.compose.material3.CardDefaults
import androidx.wear.compose.material3.FilledTonalButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.ListHeader
import androidx.wear.compose.material3.ListHeaderDefaults
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.OpenOnPhoneDialog
import androidx.wear.compose.material3.OpenOnPhoneDialogDefaults
import androidx.wear.compose.material3.OutlinedButton
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import androidx.wear.compose.material3.openOnPhoneDialogCurvedText
import com.applemusic.lyricstool.wear.EncryptedTokenStore
import com.applemusic.lyricstool.wear.ui.components.WearTextInputPill
import com.applemusic.lyricstool.wear.viewmodel.AuthViewModel

@Composable
fun AuthSetupScreen(
    viewModel: AuthViewModel
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val listState = rememberTransformingLazyColumnState()
    val transformationSpec = rememberTransformationSpec()

    LaunchedEffect(context) {
        viewModel.checkCompanionAvailability(context)
    }

    val importTokenFile = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.importTokenFile(uri)
        }
    }

    ScreenScaffold(scrollState = listState) { contentPadding ->
        TransformingLazyColumn(
            state = listState,
            contentPadding = contentPadding,
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 10.dp)
        ) {
            item(key = "header") {
                ListHeader(
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(ListHeaderDefaults.minimumTopListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec)
                ) {
                    Text(
                        "登录与连接",
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center
                    )
                }
            }

            item(key = "open_on_phone") {
                Button(
                    enabled = !state.busy,
                    onClick = { viewModel.openLoginOnPhone(context) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec),
                    icon = {
                        Icon(
                            imageVector = Icons.Default.PhoneAndroid,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                ) {
                    Text(
                        text = if (state.companion.companionInstalled) {
                            "在手机上登录（推荐）"
                        } else {
                            "在手机上打开伴侣"
                        },
                        maxLines = 1
                    )
                }
            }

            item(key = "guide") {
                Card(
                    onClick = {},
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(CardDefaults.minimumVerticalListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec)
                ) {
                    val hint = if (!state.companion.gmsAvailable) {
                        "当前环境无 Google 服务，可先在手机 WristAM 导出密钥 txt 文件，再点击下方导入。"
                    } else if (state.companion.companionInstalled) {
                        "已检测到手机 WristAM 伴侣：点击上方按钮在手机登录，再一键发送密钥到手表即可。"
                    } else {
                        "请在手机打开 WristAM 伴侣登录 Apple Music 并一键发送密钥，或直接导入密钥文件。"
                    }
                    Text(
                        text = hint,
                        style = MaterialTheme.typography.bodySmall.copy(hyphens = Hyphens.Auto),
                        textAlign = TextAlign.Center
                    )
                }
            }

            if (state.status.isNotBlank()) {
                item(key = "status") {
                    Text(
                        text = state.status,
                        style = MaterialTheme.typography.bodySmall.copy(hyphens = Hyphens.Auto),
                        color = if (state.status.contains("失败") || state.status.contains("无效") || state.status.contains("无法")) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.primary
                        },
                        textAlign = TextAlign.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                    )
                }
            }

            item(key = "import_file") {
                FilledTonalButton(
                    enabled = !state.busy,
                    onClick = {
                        try {
                            importTokenFile.launch(arrayOf("text/plain", "application/octet-stream"))
                        } catch (_: ActivityNotFoundException) {
                            viewModel.onFilePickerUnavailable()
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec)
                ) {
                    Text("选择令牌文件")
                }
            }

            item(key = "toggle_manual") {
                OutlinedButton(
                    enabled = !state.busy,
                    onClick = { viewModel.toggleManualInput() },
                    modifier = Modifier
                        .fillMaxWidth()
                        .transformedHeight(this, transformationSpec)
                        .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                    transformation = SurfaceTransformation(transformationSpec)
                ) {
                    Text(if (state.showManual) "收起手动输入" else "手动输入令牌")
                }
            }

            if (state.showManual) {
                item(key = "manual_input") {
                    WearTextInputPill(
                        value = state.tokenInput,
                        onValueChange = viewModel::onTokenInputChanged,
                        placeholder = "粘贴令牌文本",
                        modifier = Modifier.padding(vertical = 4.dp)
                    )
                }
                item(key = "manual_save") {
                    Button(
                        enabled = !state.busy && state.tokenInput.trim().length >= EncryptedTokenStore.MIN_TOKEN_LENGTH,
                        onClick = viewModel::saveManualToken,
                        modifier = Modifier
                            .fillMaxWidth()
                            .transformedHeight(this, transformationSpec)
                            .minimumVerticalContentPadding(ButtonDefaults.minimumVerticalListContentPadding),
                        transformation = SurfaceTransformation(transformationSpec)
                    ) {
                        Text(if (state.busy) "保存中…" else "保存并连接")
                    }
                }
            }
        }
    }

    val curvedStyle = OpenOnPhoneDialogDefaults.curvedTextStyle
    OpenOnPhoneDialog(
        visible = state.showOpenOnPhoneDialog,
        onDismissRequest = viewModel::dismissOpenOnPhoneDialog,
        curvedText = {
            openOnPhoneDialogCurvedText(
                text = "请在手机上继续登录",
                style = curvedStyle
            )
        }
    )
}
