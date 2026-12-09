package com.webbookarchiver.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.webbookarchiver.core.llm.ModelCatalog
import com.webbookarchiver.core.llm.ModelDownloader
import java.io.File

/**
 * Servicio en primer plano de la IA: mantiene vivo el servidor API (para que
 * otras apps lo usen con la pantalla apagada) y hace las descargas de modelos.
 * Se detiene solo cuando no queda ninguna de las dos cosas.
 */
class AiService : Service() {
    companion object {
        private const val ACTION_API_START = "com.webbookarchiver.app.API_START"
        private const val ACTION_API_STOP = "com.webbookarchiver.app.API_STOP"
        private const val ACTION_DOWNLOAD = "com.webbookarchiver.app.MODEL_DOWNLOAD"
        private const val ACTION_DOWNLOAD_CANCEL = "com.webbookarchiver.app.MODEL_CANCEL"
        private const val EXTRA_MODEL = "modelo"
        private const val EXTRA_URL = "url"
        private const val CHANNEL = "ia"
        private const val NOTIF = 20
        private const val NOTIF_DONE = 21

        private fun send(ctx: Context, i: Intent, foreground: Boolean) {
            if (foreground && Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i) else ctx.startService(i)
        }

        fun startApi(ctx: Context) = send(ctx, Intent(ctx, AiService::class.java).setAction(ACTION_API_START), true)
        fun stopApi(ctx: Context) = send(ctx, Intent(ctx, AiService::class.java).setAction(ACTION_API_STOP), false)
        fun downloadModel(ctx: Context, modelId: String) =
            send(ctx, Intent(ctx, AiService::class.java).setAction(ACTION_DOWNLOAD).putExtra(EXTRA_MODEL, modelId), true)
        fun downloadUrl(ctx: Context, url: String) =
            send(ctx, Intent(ctx, AiService::class.java).setAction(ACTION_DOWNLOAD).putExtra(EXTRA_URL, url), true)
        fun cancelDownload(ctx: Context) {
            AiEngine.download?.downloader?.cancel()
            send(ctx, Intent(ctx, AiService::class.java).setAction(ACTION_DOWNLOAD_CANCEL), false)
        }
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotify = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AiEngine.init(this)
        when (intent?.action) {
            ACTION_API_START -> {
                goForeground(api = true, download = AiEngine.downloading)
                AiEngine.config.apiWanted = true
                if (!AiEngine.startServer()) AiEngine.config.apiWanted = false
            }
            ACTION_API_STOP -> {
                AiEngine.config.apiWanted = false
                AiEngine.stopServer()
            }
            ACTION_DOWNLOAD -> {
                goForeground(api = AiEngine.serverRunning, download = true)
                startDownload(intent.getStringExtra(EXTRA_MODEL), intent.getStringExtra(EXTRA_URL))
            }
            ACTION_DOWNLOAD_CANCEL -> AiEngine.download?.downloader?.cancel()
            null -> {
                // El sistema reinició el servicio: se recupera el servidor si estaba activo.
                if (AiEngine.config.apiWanted) {
                    goForeground(api = true, download = false)
                    AiEngine.startServer()
                }
            }
        }
        stopIfIdle()
        return if (AiEngine.config.apiWanted) START_STICKY else START_NOT_STICKY
    }

    private fun startDownload(modelId: String?, url: String?) {
        if (AiEngine.downloading) {
            AiEngine.log("[IA] Ya hay una descarga en curso.")
            return
        }
        val entry = modelId?.let { ModelCatalog.byId(it) }
        val realUrl = entry?.url ?: url ?: return
        val name = entry?.fileName ?: fileNameFromUrl(realUrl)
        val d = AiEngine.Download(entry, realUrl, name)
        AiEngine.download = d
        AiEngine.changed()
        Thread({
            acquireWake()
            try {
                val dest = File(AiEngine.modelsDir(), name)
                d.downloader.download(realUrl, dest, entry?.sizeBytes, entry?.sha256) { done, total ->
                    d.done = done; d.total = total
                    val now = System.currentTimeMillis()
                    if (now - lastNotify > 1000) {
                        lastNotify = now
                        notifyProgress()
                        AiEngine.changed()
                    }
                }
                if (dest.name.endsWith(".gguf") && !ModelDownloader.isGguf(dest)) {
                    dest.delete()
                    throw IllegalStateException("el archivo descargado no es un modelo GGUF")
                }
                if (AiEngine.activeModel() == null) AiEngine.setActiveModel(dest)
                AiEngine.log("[IA] Modelo descargado: $name")
                notifyDone("Modelo descargado", name)
            } catch (e: ModelDownloader.CancelledException) {
                d.error = "Cancelada (se continuará donde se quedó si la repites)"
                AiEngine.log("[IA] Descarga cancelada.")
            } catch (e: Throwable) {
                d.error = e.message ?: e.javaClass.simpleName
                AiEngine.log("[IA] Error en la descarga: ${d.error}")
                notifyDone("Error al descargar el modelo", d.error!!)
            } finally {
                d.finished = true
                releaseWake()
                AiEngine.changed()
                stopIfIdle()
            }
        }, "descarga-modelo").start()
    }

    private fun fileNameFromUrl(url: String): String {
        val raw = url.substringBefore('?').substringAfterLast('/').ifEmpty { "modelo.gguf" }
        val safe = raw.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return if (ModelCatalog.isModelFile(safe)) safe else "$safe.gguf"
    }

    private fun acquireWake() {
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WebBookArchiver:modelo").apply { acquire(3 * 60 * 60 * 1000L) }
    }

    private fun releaseWake() {
        try { wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
    }

    @Synchronized
    private fun stopIfIdle() {
        if (!AiEngine.serverRunning && !AiEngine.downloading) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        } else {
            notifyProgress()
        }
    }

    // ------------------------------------------------------------ notificaciones
    private fun channel() {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, "IA y servidor API", NotificationManager.IMPORTANCE_LOW))
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 2, Intent(this, AiActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val lines = mutableListOf<String>()
        AiEngine.server?.takeIf { it.isRunning }?.let {
            lines += "API activa en ${if (AiEngine.config.apiLan) "la red local" else "127.0.0.1"}:${it.boundPort}"
        }
        val d = AiEngine.download
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(if (AiEngine.downloading) android.R.drawable.stat_sys_download else android.R.drawable.stat_notify_sync_noanim)
            .setContentTitle("Web Book Archiver · IA")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
        if (d != null && !d.finished) {
            val pct = if (d.total > 0) (d.done * 100 / d.total).toInt() else 0
            lines += "Descargando ${d.fileName}: $pct %"
            b.setProgress(100, pct, d.total <= 0)
            val cancel = PendingIntent.getService(
                this, 3, Intent(this, AiService::class.java).setAction(ACTION_DOWNLOAD_CANCEL),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            b.addAction(Notification.Action.Builder(null, "Cancelar descarga", cancel).build())
        }
        if (AiEngine.serverRunning) {
            val stop = PendingIntent.getService(
                this, 4, Intent(this, AiService::class.java).setAction(ACTION_API_STOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            b.addAction(Notification.Action.Builder(null, "Parar API", stop).build())
        }
        val text = lines.joinToString("\n").ifEmpty { "Preparando…" }
        return b.setContentText(text).setStyle(Notification.BigTextStyle().bigText(text)).build()
    }

    /**
     * En Android 14+ el servidor usa el tipo "specialUse" (sin límite de tiempo) y
     * las descargas "dataSync" (Android 15 lo limita a 6 h al día).
     */
    private fun goForeground(api: Boolean, download: Boolean) {
        channel()
        val n = buildNotification()
        when {
            Build.VERSION.SDK_INT >= 34 -> {
                var type = 0
                if (api) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                if (download || type == 0) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                startForeground(NOTIF, n, type)
            }
            Build.VERSION.SDK_INT >= 29 -> startForeground(NOTIF, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            else -> startForeground(NOTIF, n)
        }
    }

    private fun notifyProgress() {
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF, buildNotification())
        } catch (_: SecurityException) {}
    }

    private fun notifyDone(title: String, text: String) {
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(PendingIntent.getActivity(this, 5, Intent(this, AiActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
            .build()
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF_DONE, n)
        } catch (_: SecurityException) {}
    }

    override fun onDestroy() {
        AiEngine.download?.downloader?.cancel()
        AiEngine.stopServer()
        releaseWake()
        super.onDestroy()
    }
}
