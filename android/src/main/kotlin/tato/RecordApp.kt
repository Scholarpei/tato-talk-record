package tato

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.work.*
import coil.ImageLoader
import coil.ImageLoaderFactory
import java.io.File
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString

class DeviceSecrets(context: Context) {
    private val store = context.getSharedPreferences("local-access", Context.MODE_PRIVATE)
    private val key by lazy {
        val alias = "tato-device-access"
        val vault = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (vault.getKey(alias, null) as? SecretKey) ?: KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore"
        ).run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
            generateKey()
        }
    }

    fun save(name: String, value: String?) {
        if (value == null) {
            if (!store.edit().remove(name).commit()) {
                TatoDiagnostics.error("secrets", "remove commit failed name=$name")
            }
            return
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        cipher.updateAAD(name.toByteArray())
        val data = cipher.iv + cipher.doFinal(value.toByteArray())
        if (!store.edit().putString(name, Base64.encodeToString(data, Base64.NO_WRAP)).commit()) {
            TatoDiagnostics.error("secrets", "save commit failed name=$name")
        }
    }

    fun read(name: String): String? {
        val raw = store.getString(name, null) ?: return null
        return runCatching {
            val data = Base64.decode(raw, Base64.DEFAULT)
            if (data.size < 12) null else {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, 12))
                cipher.updateAAD(name.toByteArray())
                cipher.doFinal(data, 12, data.size - 12).decodeToString()
            }
        }.getOrNull()
    }
}

open class RecordApp : Application(), ImageLoaderFactory {
    override fun newImageLoader() = ImageLoader.Builder(this)
        .okHttpClient { okhttp3.OkHttpClient.Builder().eventListener(library.traffic.listener(TrafficKind.POSTER)).build() }
        .build()

    override fun onCreate() {
        super.onCreate()
        TatoDiagnostics.install(this)
        NativeTatoSource.restoreRoute(this)
    }

    val library by lazy { Library(File(noBackupFilesDir, "library.sqlite").path) }
    val secrets by lazy { DeviceSecrets(this) }
    val tatoMedia by lazy { TatoPersonalMedia(this) }
    internal val previewQueue by lazy { PreviewWorkQueue() }
    open val media by lazy {
        MediaAccess(
            library,
            RangeCache(
                File(noBackupFilesDir, "media/ranges"),
                capacity = 1024L * 1024 * 1024,
                traffic = library.traffic
            ),
            { account -> secrets.read(account)?.let { TatoBot(it) } },
            { video -> tatoMedia.poster(video) },
            { video -> tatoMedia.source(video) },
            tatoMedia::readBlock,
            tatoMedia::retainedSource
        ).apply {
            onPrioritizePlayback = { previewQueue.cancelAll() }
        }
    }
    open val bridge by lazy {
        Bridge(media.cache) { video, _, offset, amount, ticket ->
            tatoMedia.readBlock(video, offset, amount, ticket)
        }.apply {
            parallelism = library.setting("lanes")?.toIntOrNull()?.coerceIn(1, MAX_DOWNLOAD_LANES) ?: MAX_DOWNLOAD_LANES
        }
    }
    val previewDir by lazy { File(cacheDir, "preview").also { it.mkdirs() } }
    val metered: Boolean
        get() {
            val connectivity = getSystemService(ConnectivityManager::class.java)
            val wifiConnected = connectivity.allNetworks.any { network ->
                connectivity.getNetworkCapabilities(network)?.let { capabilities ->
                    capabilities.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) &&
                        capabilities.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET)
                } == true
            }
            return !wifiConnected && connectivity.isActiveNetworkMetered
        }

    fun tatoAuthorized(): Boolean = library.setting("tatoSource") == "1" &&
        File(noBackupFilesDir, "tato-source/authkey.bin").length() == 256L

    open fun pairing(): Pairing? = secrets.read("sync")?.let { format.decodeFromString(it) }

    fun connect(pairing: Pairing) {
        secrets.save("sync", format.encodeToString(pairing))
        WorkManager.getInstance(this).enqueueUniquePeriodicWork(
            "directory-periodic", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<DirectoryWorker>(30, TimeUnit.MINUTES)
                .setConstraints(online).build()
        )
        enqueueSync()
    }

    fun enqueueSync() {
        if (library.setting("linked") != "1") return
        WorkManager.getInstance(this).enqueueUniqueWork(
            "directory-sync", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<DirectoryWorker>().setInitialDelay(3, TimeUnit.SECONDS)
                .setConstraints(online).build()
        )
    }

    fun disconnect() {
        secrets.save("sync", null)
        library.set("linked", "0")
        WorkManager.getInstance(this).cancelUniqueWork("directory-periodic")
        WorkManager.getInstance(this).cancelUniqueWork("directory-sync")
    }

    private val online get() = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
}

class DirectoryWorker(context: Context, parameters: WorkerParameters) : CoroutineWorker(context, parameters) {
    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val app = applicationContext as RecordApp
        try {
            val pairing = app.pairing() ?: return@withContext Result.success()
            SyncClient(app.library, pairing).sync()
            app.library.set("lastSync", System.currentTimeMillis().toString())
            app.library.set("syncError", "")
            Result.success()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            TatoDiagnostics.error("sync", "worker failed attempt=$runAttemptCount", failure)
            app.library.set("syncError", "同步尚未完成，请检查设备授权和网络")
            if (runAttemptCount < 4) Result.retry() else Result.failure()
        }
    }
}
