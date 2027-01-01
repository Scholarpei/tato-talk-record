package tato

import android.app.Application
import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Email
import androidx.compose.material.icons.outlined.LockOpen
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

data class NativeSourceResult(
    val ok: Boolean,
    val status: String,
    val code: String,
    val codeLength: Int,
    val delivery: String
)

internal class NativeTatoSource {
    private val loaded by lazy {
        System.loadLibrary("tatorecord_source")
    }

    private external fun accountScope(configDir: String, endpoint: String): String
    private external fun establishSession(configDir: String, endpoint: String): String
    private external fun resetMediaPool()
    private external fun routeInfo(measure: Boolean, auto: Boolean): String
    external fun preferRoute(address: String)

    fun routes(measure: Boolean): JSONObject {
        loaded
        return JSONObject(routeInfo(measure, endpoint == "auto"))
    }
    private external fun resolveMedia(
        configDir: String, endpoint: String, chat: String, message: Long,
        account: String, origin: String, referenceVersion: Int, mediaId: String, version: Long, size: Long
    ): Boolean

    private external fun sendEmailCode(
        configDir: String,
        endpoint: String,
        email: String,
        deviceModel: String,
        systemVersion: String,
        systemLanguage: String,
        appLanguage: String
    ): String
    private external fun signInWithEmailCode(code: String): String
    private external fun listDialogs(configDir: String, endpoint: String): String
    private external fun messageState(
        configDir: String, endpoint: String, account: String, chat: String, message: Long
    ): String
    private external fun history(
        configDir: String,
        endpoint: String,
        account: String,
        peerType: String,
        peerId: Long,
        offsetId: Long,
        limit: Int,
        fast: Boolean
    ): String
    private external fun setFastHistory(enabled: Boolean)
    private external fun flushMediaRegistry(configDir: String): String
    private external fun fetchAvatar(
        configDir: String,
        endpoint: String,
        account: String,
        peerType: String,
        peerId: Long,
        outputPath: String
    ): String
    private external fun fetchThumbnail(
        configDir: String,
        endpoint: String,
        account: String,
        origin: String,
        referenceVersion: Int,
        mediaId: String,
        version: Long,
        size: Long,
        outputPath: String
    ): String
    private external fun probeMedia(
        configDir: String, endpoint: String, account: String, origin: String, referenceVersion: Int,
        mediaId: String, version: Long, size: Long
    ): String
    private external fun readRange(
        configDir: String,
        endpoint: String,
        account: String,
        origin: String,
        referenceVersion: Int,
        mediaId: String,
        version: Long,
        size: Long,
        offset: Long,
        length: Int
    ): ByteArray?

    fun establish(configDir: File) = call {
        establishSession(configDir.path, endpoint)
    }

    fun sendCode(configDir: File, email: String) = call {
        sendEmailCode(
            configDir.path,
            endpoint,
            email,
            cliDeviceModel,
            cliSystemVersion,
            cliSystemLanguage,
            cliAppLanguage
        )
    }

    fun verify(code: String) = call {
        signInWithEmailCode(code)
    }

    private val Video.attachment: String get() = "$chat:$message:$slot"

    fun scope(configDir: File): String {
        loaded
        return accountScope(configDir.path, endpoint).also {
            check(it.matches(Regex("tato:[0-9a-f]{64}"))) {
                if (it in setOf("SELF_VECTOR", "SELF_CONSTRUCTOR", "SELF_FLAGS", "SESSION_MISSING", "NETWORK_OR_PROTOCOL"))
                    it else "SELF_UNAVAILABLE"
            }
        }
    }

    fun dialogs(configDir: File): String {
        loaded
        return listDialogs(configDir.path, endpoint)
    }

    fun messageStatus(configDir: File, video: Video): String {
        loaded
        val id = video.message.toLongOrNull() ?: return "unknown"
        return messageState(configDir.path, endpoint, video.account, video.chat, id)
    }

    fun history(configDir: File, dialog: TatoDialog, offsetId: Long, limit: Int, fast: Boolean): String {
        loaded
        return history(configDir.path, endpoint, dialog.account, dialog.peerType, dialog.peerId, offsetId, limit, fast)
    }

    fun fastHistory(enabled: Boolean) {
        loaded
        setFastHistory(enabled)
    }

    fun flushMediaRegistry(configDir: File) {
        loaded
        parse(flushMediaRegistry(configDir.path))
    }


    fun avatar(configDir: File, account: String, peerType: String, peerId: Long, output: File) = call {
        fetchAvatar(configDir.path, endpoint, account, peerType, peerId, output.path)
    }

    fun thumbnail(configDir: File, video: Video, output: File) = call {
        fetchThumbnail(configDir.path, endpoint, video.account, video.attachment, video.referenceVersion,
            video.mediaId, video.version, video.size, output.path)
    }

    fun probe(configDir: File, video: Video) = call {
        probeMedia(configDir.path, endpoint, video.account, video.attachment, video.referenceVersion,
            video.mediaId, video.version, video.size)
    }

    fun range(configDir: File, video: Video, offset: Long, length: Int, address: String = endpoint): ByteArray? {
        loaded
        return readRange(configDir.path, address, video.account, video.attachment, video.referenceVersion,
            video.mediaId, video.version, video.size, offset, length)
    }

    fun releaseMedia() {
        loaded
        resetMediaPool()
    }

    fun resolve(configDir: File, video: Video): Boolean {
        loaded
        val message = video.message.toLongOrNull() ?: return false
        return resolveMedia(configDir.path, endpoint, video.chat, message,
            video.account, video.attachment, video.referenceVersion, video.mediaId, video.version, video.size)
    }

    private fun call(block: () -> String): NativeSourceResult {
        loaded
        return parse(block())
    }

    companion object {
        @Volatile var endpoint = "auto"
            private set

        fun restoreRoute(app: Application) {
            endpoint = app.getSharedPreferences("tato-routes", 0).getString("endpoint", null) ?: "auto"
        }

        fun selectRoute(app: Application, address: String) {
            endpoint = address
            app.getSharedPreferences("tato-routes", 0).edit().putString("endpoint", address).apply()
        }
        private val cliDeviceModel: String
            get() = "${Build.MANUFACTURER} ${Build.MODEL}".trim().ifBlank { "Android unknown" }
        private val cliSystemVersion: String
            get() = "SDK ${Build.VERSION.SDK_INT}"
        private val cliSystemLanguage: String
            get() = Locale.getDefault().toLanguageTag().ifBlank { "en-US" }
        private val cliAppLanguage = "zh-CN"

        private fun parse(raw: String): NativeSourceResult {
            val json = JSONObject(raw)
            return NativeSourceResult(
                ok = json.optBoolean("ok"),
                status = json.optString("status"),
                code = json.optString("code"),
                codeLength = json.optInt("code_length", 6),
                delivery = json.optString("delivery")
            )
        }
    }
}

class TatoLoginViewModel(application: Application) : AndroidViewModel(application) {
    private val native = NativeTatoSource()
    private val configDir = File(application.noBackupFilesDir, "tato-source")

    var email by mutableStateOf("")
    var code by mutableStateOf("")
    var busy by mutableStateOf(false)
    var codeRequested by mutableStateOf(false)
    var authorized by mutableStateOf(hasSession())
    var error by mutableStateOf("")
    var notice by mutableStateOf("")
    var delivery by mutableStateOf("")
    var cleanupFailed by mutableStateOf(false)
    var codeLength by mutableIntStateOf(6)

    fun refresh() {
        authorized = hasSession()
    }

    fun sendCode() {
        if (busy) return
        val address = email.trim()
        if (!address.contains('@') || address.startsWith('@') || address.endsWith('@')) {
            error = "请输入正确的邮箱地址"
            return
        }
        busy = true
        error = ""
        notice = ""
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    if (!hasTransportKey()) {
                        val created = native.establish(configDir)
                        if (!created.ok) return@withContext created
                    }
                    native.sendCode(configDir, address)
                }
                if (!result.ok) {
                    error = message(result.code)
                    return@launch
                }
                if (result.status == "captcha_required") {
                    error = "Tato 要求完成额外验证，当前登录流程尚未接入该验证页"
                    return@launch
                }
                codeRequested = result.status == "code_sent"
                codeLength = result.codeLength.coerceIn(4, 10)
                delivery = when (result.delivery) {
                    "email" -> "邮件"
                    "app" -> "已登录设备"
                    "sms" -> "短信"
                    else -> "验证码"
                }
                notice = "验证码已发送，请检查邮箱及垃圾邮件目录"
            } catch (_: UnsatisfiedLinkError) {
                error = "当前安装包尚未包含 Tato 来源库，请重新构建 Android 原生模块"
            } catch (_: Exception) {
                error = "暂时无法连接 Tato，请检查网络后重试"
            } finally {
                busy = false
            }
        }
    }

    fun verify() {
        if (busy) return
        if (code.isBlank()) {
            error = "请输入验证码"
            return
        }
        busy = true
        error = ""
        notice = ""
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { native.verify(code.trim()) }
                if (!result.ok) {
                    error = message(result.code)
                    return@launch
                }
                if (result.status == "password_required") {
                    error = "这个账号启用了二次密码，密码登录页将在下一步接入"
                    return@launch
                }
                if (result.status == "authorized") {
                    withContext(Dispatchers.IO) {
                        val app = getApplication<RecordApp>()
                        app.library.beginTatoLogin()
                        runCatching { app.tatoMedia.ensureAccount() }.getOrNull()
                    }
                    code = ""
                    email = ""
                    codeRequested = false
                    notice = "Tato 邮箱账号已验证，会话只保存在本机"
                    authorized = hasSession()
                }
            } catch (_: UnsatisfiedLinkError) {
                error = "当前安装包尚未包含 Tato 来源库，请重新构建 Android 原生模块"
            } catch (_: Exception) {
                error = "验证码验证未完成，请检查网络后重试"
            } finally {
                busy = false
            }
        }
    }

    fun resetCodeRequest() {
        codeRequested = false
        code = ""
        error = ""
        notice = ""
    }

    fun forget(source: TatoSourceViewModel) {
        if (busy) return
        busy = true
        cleanupFailed = false
        source.reset()
        authorized = false
        email = ""
        delivery = ""
        codeRequested = false
        code = ""
        notice = ""
        error = ""
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val app = getApplication<RecordApp>()
                    app.tatoMedia.disconnect()
                    app.media.forgetAddresses()
                    val key = File(configDir, "authkey.bin")
                    check(key.delete() || !key.exists())
                    native.releaseMedia()
                    check(configDir.deleteRecursively())
                    app.media.cache.clearPersonal()
                }
            } catch (_: Exception) {
                cleanupFailed = true
                error = "本机会话清理未完成，请重试"
            } finally {
                busy = false
            }
        }
    }

    private fun hasTransportKey() = File(configDir, "authkey.bin").length() == 256L

    private fun hasSession() = hasTransportKey() &&
        getApplication<RecordApp>().library.setting("tatoSource") == "1"

    private fun message(code: String): String = when {
        code.startsWith("EMAIL_INVALID") -> "邮箱地址无法登录，请检查拼写"
        code.startsWith("EMAIL_CODE_INVALID") -> "验证码不正确，请重新输入"
        code.startsWith("EMAIL_CODE_EXPIRED") -> "验证码已过期，请重新发送"
        code.startsWith("FLOOD_WAIT") -> "请求过于频繁，请稍后再试"
        code == "CODE_REQUEST_EXPIRED" -> "验证码请求已失效，请重新发送"
        code.startsWith("NETWORK") -> "无法连接 Tato，请检查网络后重试"
        code == "SESSION_MISSING" -> "本机会话尚未建立，请重新登录"
        else -> "Tato 没有接受这次请求 · " + code.ifBlank { "未知错误" }
    }
}

@Composable
fun TatoLoginSheet(owner: LibraryViewModel, openSource: () -> Unit, close: () -> Unit,
                   afterLogin: (() -> Unit)? = null) {
    val vm = androidx.lifecycle.viewmodel.compose.viewModel<TatoLoginViewModel>()
    val source = androidx.lifecycle.viewmodel.compose.viewModel<TatoSourceViewModel>()
    LaunchedEffect(Unit) { vm.refresh() }
    var previous by androidx.compose.runtime.remember { mutableStateOf(vm.authorized) }
    LaunchedEffect(vm.authorized, vm.busy) {
        if (!vm.busy && previous != vm.authorized) {
            previous = vm.authorized
            owner.reload(Browse(), true)
            if (vm.authorized) afterLogin?.invoke()
        }
    }
    Panel("Tato 邮箱登录", close) {
        if (vm.cleanupFailed) {
            Text(vm.error, color = androidx.compose.material3.MaterialTheme.colorScheme.error)
            Button(onClick = { vm.forget(source) }) { Text("重新清理本机会话") }
            return@Panel
        }
        if (vm.authorized) {
            Row {
                androidx.compose.material3.Icon(Icons.Outlined.LockOpen, null, tint = Aqua)
                Text("本机会话已保存", Modifier.padding(start = 10.dp), color = Aqua)
            }
            Description("退出后仍可查看本地目录、已有封面、观看记录和收藏夹。")
            if (vm.notice.isNotBlank()) Text(vm.notice, color = Aqua)
            Spacer(Modifier.height(8.dp))
            Button(onClick = openSource, modifier = Modifier.fillMaxWidth()) {
                Text("选择对话并读取视频")
            }
            TextButton(onClick = { vm.forget(source) }, enabled = !vm.busy) { Text("退出并删除本机会话") }
            return@Panel
        }

        Text("从邮箱接收验证码", style = MaterialTheme.typography.titleMedium)
        Description("使用与官方 TatoTalk 相同的账号。验证码只提交给 Tato，不保存到视频库或同步服务。")
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = vm.email,
            onValueChange = {
                vm.email = it.trim()
                vm.error = ""
            },
            modifier = Modifier.fillMaxWidth(),
            label = { Text("邮箱地址") },
            leadingIcon = { androidx.compose.material3.Icon(Icons.Outlined.Email, null, tint = Hint) },
            singleLine = true,
            enabled = !vm.busy && !vm.codeRequested,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Send)
        )
        if (vm.codeRequested) {
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = vm.code,
                onValueChange = {
                    vm.code = it.filter(Char::isLetterOrDigit).take(vm.codeLength)
                    vm.error = ""
                },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("邮件验证码 · " + vm.delivery) },
                singleLine = true,
                enabled = !vm.busy,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done)
            )
        }
        if (vm.error.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(vm.error, color = androidx.compose.ui.graphics.Color(0xFFFFB4AB))
        }
        if (vm.notice.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(vm.notice, color = Aqua)
        }
        Spacer(Modifier.height(12.dp))
        HorizontalDivider(color = Layer)
        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!vm.codeRequested) {
                Button(onClick = vm::sendCode, enabled = !vm.busy && vm.email.isNotBlank()) {
                    if (vm.busy) CircularProgressIndicator(Modifier.height(18.dp),
                        color = MaterialTheme.colorScheme.onPrimary, strokeWidth = 2.dp)
                    else Text("发送验证码")
                }
            } else {
                Button(onClick = vm::verify, enabled = !vm.busy && vm.code.isNotBlank()) {
                    if (vm.busy) CircularProgressIndicator(Modifier.height(18.dp),
                        color = MaterialTheme.colorScheme.onPrimary, strokeWidth = 2.dp)
                    else Text("验证并登录")
                }
                TextButton(onClick = vm::resetCodeRequest, enabled = !vm.busy) { Text("更换邮箱") }
            }
        }
    }
}
