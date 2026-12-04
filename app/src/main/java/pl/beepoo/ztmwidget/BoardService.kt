package pl.beepoo.ztmwidget

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.appwidget.AppWidgetManager
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Serce widgetu: co sekundę przerysowuje tablicę (zegar, miganie ">>>"), a co [FETCH_MS]
 * pobiera odjazdy – tylko przy włączonym ekranie i w godzinach z harmonogramu.
 * Poza harmonogramem tablica pokazuje „wstrzymane” i usługa tylko czeka (bez sieci).
 * Usługa pierwszoplanowa to jedyny sposób na pewne odświeżanie co sekundę.
 */
class BoardService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var loop: Job? = null
    private var lastActive: Boolean? = null

    private val screenReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_ON) {
                // Ekran włączony: natychmiastowe obudzenie pętli, pobranie świeżych odjazdów i render!
                loop?.cancel()
                loop = scope.launch { runLoop() }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val filter = android.content.IntentFilter(Intent.ACTION_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(screenReceiver, filter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!goForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        isRunning = true
        val tapped = intent?.action == ACTION_TAP
        if (tapped) onTap(intent!!.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 0))
        val prefs = Prefs(this)
        if (Widgets.ids(this).isEmpty() || (!prefs.monitoring && System.currentTimeMillis() >= prefs.manualUntil)) {
            Widgets.renderAll(this)
            stopSelf()
            return START_NOT_STICKY
        }
        // Dotknięcie budzi pętlę od razu (nawet gdy śpi 15 s), żeby pobrać odjazdy bez czekania.
        if (tapped || loop?.isActive != true) {
            loop?.cancel()
            loop = scope.launch { runLoop() }
        }
        return START_STICKY
    }

    /** Dotknięcie widgetu: natychmiastowe pobranie, a poza harmonogramem – obudzenie na 5 minut. */
    private fun onTap(widgetId: Int) {
        val prefs = Prefs(this)
        val now = System.currentTimeMillis()
        if (!prefs.inSchedule()) prefs.manualUntil = now + MANUAL_MS
        prefs.stopFor(widgetId)?.let {
            val st = Widgets.states.getOrPut(it.id) { StopState() }
            st.lastAttempt = 0L
            st.refreshing = true
        }
        Widgets.renderAll(this)
    }

    private suspend fun runLoop() {
        val power = getSystemService(PowerManager::class.java)
        val statusChecker = AppStatusChecker(this)
        var lastStatusCheckAt = 0L
        while (scope.isActive) {
            val now = System.currentTimeMillis()
            if (now - lastStatusCheckAt >= STATUS_CHECK_MS) {
                val gate = statusChecker.check()
                lastStatusCheckAt = System.currentTimeMillis()
                if (gate is AppGate.Blocked) {
                    Widgets.renderAll(this)
                    stopSelf()
                    return
                }
            }
            val isInteractive = power?.isInteractive != false
            val prefs = Prefs(this)
            val ids = Widgets.ids(this)
            if (ids.isEmpty() || (!prefs.monitoring && now >= prefs.manualUntil)) {
                Widgets.renderAll(this)
                stopSelf()
                return
            }
            val active = prefs.active(now)
            if (active != lastActive) {
                lastActive = active
                updateNotification(active)
                Widgets.renderAll(this)
            }
            if (!active) {
                delay(15_000L)
                continue
            }
            if (isInteractive) {
                fetchDue(prefs, ids, now)
                if (Widgets.renderAll(this)) {
                    // Przewijany napis: klatka co ~1 diodę (10/s), tylko przy włączonym ekranie.
                    delay(FRAME_MS - (System.currentTimeMillis() % FRAME_MS))
                } else {
                    // Następne tyknięcie tuż po granicy pełnej sekundy: zegar zmienia się równo.
                    delay(1_000L - (System.currentTimeMillis() % 1_000L) + 15L)
                }
            } else {
                // Ekran wyłączony: śpimy 15 s bez zbędnych wybudzeń CPU i bez renderowania.
                // Włączenie ekranu (ACTION_SCREEN_ON) natychmiast anuluje to uśpienie i odświeża tablicę!
                delay(15_000L)
            }
        }
    }

    private fun fetchDue(prefs: Prefs, ids: IntArray, now: Long) {
        val stopIds = ids.asList().mapNotNull { prefs.stopFor(it)?.id }.toSet()
        for (id in stopIds) {
            val st = Widgets.states.getOrPut(id) { StopState() }
            if (st.loading || now - st.lastAttempt < FETCH_MS) continue
            st.loading = true
            st.lastAttempt = now
            scope.launch(Dispatchers.IO) {
                try {
                    st.board = Sdip.fetchBoard(id)
                    st.failed = false
                } catch (e: Exception) {
                    Log.w(TAG, "fetch $id failed", e)
                    st.failed = true
                    // Po błędzie spróbuj ponownie szybciej niż za 20 s.
                    st.lastAttempt = System.currentTimeMillis() - FETCH_MS + RETRY_MS
                } finally {
                    st.loading = false
                    st.refreshing = false
                    Widgets.renderAll(this@BoardService)
                }
            }
        }
    }

    private fun goForeground(): Boolean = try {
        val type = if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(this, Prefs(this).active()), type)
        true
    } catch (e: Exception) {
        Log.w(TAG, "startForeground failed", e)
        false
    }

    private fun updateNotification(active: Boolean) {
        try {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(this, active))
        } catch (_: Exception) {
        }
    }

    override fun onDestroy() {
        isRunning = false
        try { unregisterReceiver(screenReceiver) } catch (_: Exception) {}
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ZTMWidget"
        const val ACTION_TAP = "pl.beepoo.ztmwidget.TAP"
        private const val CHANNEL = "board"
        private const val NOTIFICATION_ID = 3001
        private const val FETCH_MS = 20_000L
        private const val STATUS_CHECK_MS = 5 * 60_000L
        private const val RETRY_MS = 5_000L
        private const val MANUAL_MS = 5 * 60_000L
        private val FRAME_MS = (1_000f / LedRenderer.SCROLL_DOTS_PER_S).toLong()

        @Volatile
        var isRunning = false
            private set

        private fun notification(ctx: Context, active: Boolean): Notification {
            val nm = ctx.getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Tablica przystankowa", NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(
                ctx, 1, Intent(ctx, ConfigActivity::class.java),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            return NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_notify)
                .setContentTitle(if (active) "Tablica przystankowa na żywo" else "Tablica wstrzymana")
                .setContentText(if (active) "Odjazdy co 20 s, zegar co 1 s (przy włączonym ekranie)" else "Poza godzinami z harmonogramu – bez pobierania danych")
                .setOngoing(true)
                .setSilent(true)
                .setShowWhen(false)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(open)
                .build()
        }

        /** Uruchamia usługę (np. z aktywności, po starcie telefonu). Z tła Android może odmówić. */
        fun start(ctx: Context) {
            val prefs = Prefs(ctx)
            if (!prefs.monitoring && System.currentTimeMillis() >= prefs.manualUntil) return
            if (Widgets.ids(ctx).isEmpty()) return
            try {
                ContextCompat.startForegroundService(ctx.applicationContext, Intent(ctx, BoardService::class.java))
            } catch (e: Exception) {
                Log.w(TAG, "Cannot start BoardService", e)
            }
        }

        fun stop(ctx: Context) {
            try {
                ctx.applicationContext.stopService(Intent(ctx, BoardService::class.java))
            } catch (_: Exception) {
            }
        }
    }
}
