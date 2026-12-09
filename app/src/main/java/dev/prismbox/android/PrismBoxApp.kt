package dev.prismbox.android

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import dev.prismbox.android.core.CoreController
import dev.prismbox.android.core.EmulatorDetector
import dev.prismbox.android.data.AppRepository
import go.Seq
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.SetupOptions
import java.io.File
import java.util.Locale

class PrismBoxApp : Application() {

    lateinit var repository: AppRepository
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        repository = AppRepository(this)
        EmulatorDetector.detect()
        createNotificationChannels()
        initSingBoxCore()
        CoreController.bindRepository(repository)
    }

    private fun initSingBoxCore() {
        runCatching {
            Seq.setContext(applicationContext)
            Libbox.setLocale(Locale.getDefault().toLanguageTag().replace('-', '_'))

            val baseDir = File(filesDir, "singbox").apply { mkdirs() }
            val workDir = File(getExternalFilesDir(null) ?: filesDir, "working").apply { mkdirs() }
            val tempDir = File(cacheDir, "singbox_tmp").apply { mkdirs() }

            val options = SetupOptions().apply {
                basePath = baseDir.absolutePath
                workingPath = workDir.absolutePath
                tempPath = tempDir.absolutePath
                fixAndroidStack = true
                logMaxLines = 500L
                debug = false
                appVersion = BuildConfig.VERSION_NAME
                appMarketingVersion = BuildConfig.VERSION_NAME
            }
            Libbox.setup(options)
        }.onFailure { err ->
            CoreController.appendAppLog("ERROR", "初始化 libbox 内核异常: ${err.message}")
        }
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID_CORE,
                getString(R.string.notif_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_desc)
                setShowBadge(false)
            }
            manager.createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_ID_CORE = "prismbox_core_channel"
        const val NOTIFICATION_ID_CORE = 2026

        @Volatile
        lateinit var instance: PrismBoxApp
            private set
    }
}
