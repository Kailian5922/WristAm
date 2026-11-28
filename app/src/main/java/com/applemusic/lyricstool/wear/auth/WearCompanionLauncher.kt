package com.applemusic.lyricstool.wear.auth

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.wear.phone.interactions.PhoneTypeHelper
import androidx.wear.remote.interactions.RemoteActivityHelper
import com.applemusic.android.util.Logx
import com.google.android.gms.common.ConnectionResult
import com.google.android.gms.common.GoogleApiAvailability
import com.google.android.gms.wearable.CapabilityClient
import com.google.android.gms.wearable.Wearable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext

data class CompanionAvailability(
    val phoneType: Int = PhoneTypeHelper.DEVICE_TYPE_UNKNOWN,
    val companionInstalled: Boolean = false,
    val companionNodeId: String? = null,
    val gmsAvailable: Boolean = true
)

/**
 * 手表端 ⇄ 手机伴侣双向检测与远程拉起工具（遵循「独立应用 / 发现设备 / 身份验证」指南）：
 * - 使用 [CapabilityClient] 检测配对手机是否安装了声明 `wristam_phone_companion` 能力的伴侣 App；
 * - 使用 [PhoneTypeHelper] 识别配对手机为 Android / iOS；
 * - 使用 [RemoteActivityHelper] 在配对手机上一键打开 WristAM 登录页（`wristam://login`）
 *   或未安装时回退打开网页登录说明 / 商店页。
 */
object WearCompanionLauncher {
    private const val TAG = "WearCompanionLauncher"
    const val CAPABILITY_PHONE_COMPANION = "wristam_phone_companion"
    private const val LOGIN_DEEP_LINK = "wristam://login"
    private const val APPLE_MUSIC_WEB_URL = "https://music.apple.com/"

    suspend fun checkCompanion(context: Context): CompanionAvailability = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val phoneType = try {
            PhoneTypeHelper.getPhoneDeviceType(appCtx)
        } catch (_: Throwable) {
            PhoneTypeHelper.DEVICE_TYPE_UNKNOWN
        }
        val gmsOk = try {
            GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(appCtx) == ConnectionResult.SUCCESS
        } catch (_: Throwable) {
            false
        }
        if (!gmsOk) {
            return@withContext CompanionAvailability(
                phoneType = phoneType,
                companionInstalled = false,
                companionNodeId = null,
                gmsAvailable = false
            )
        }
        val nodeId = try {
            val info = Wearable.getCapabilityClient(appCtx)
                .getCapability(CAPABILITY_PHONE_COMPANION, CapabilityClient.FILTER_REACHABLE)
                .await()
            info.nodes.firstOrNull { it.isNearby }?.id ?: info.nodes.firstOrNull()?.id
        } catch (t: Throwable) {
            Logx.w(TAG, "检测手机伴侣能力失败：${t.message}")
            null
        }
        CompanionAvailability(
            phoneType = phoneType,
            companionInstalled = nodeId != null,
            companionNodeId = nodeId,
            gmsAvailable = true
        )
    }

    /**
     * 通过 RemoteActivityHelper 在配对手机上打开 WristAM 伴侣登录页；
     * 若手机端未声明伴侣能力，仍尝试拉起 `wristam://login` 并在失败时给出清晰提示。
     */
    suspend fun openLoginOnPhone(context: Context, availability: CompanionAvailability? = null): Result<String> =
        withContext(Dispatchers.IO) {
            runCatching {
                val appCtx = context.applicationContext
                val info = availability ?: checkCompanion(appCtx)
                val targetUri = when {
                    info.phoneType == PhoneTypeHelper.DEVICE_TYPE_IOS -> Uri.parse(APPLE_MUSIC_WEB_URL)
                    else -> Uri.parse(LOGIN_DEEP_LINK)
                }
                val intent = Intent(Intent.ACTION_VIEW)
                    .addCategory(Intent.CATEGORY_BROWSABLE)
                    .setData(targetUri)

                val helper = RemoteActivityHelper(appCtx)
                helper.startRemoteActivity(intent, info.companionNodeId).await()
                if (info.phoneType == PhoneTypeHelper.DEVICE_TYPE_IOS) {
                    "已在配对 iPhone 打开网页，请导出令牌后导入手表"
                } else {
                    "已在配对手机上打开 WristAM 伴侣，请完成登录并点一键同步"
                }
            }
        }
}
