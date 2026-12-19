package app.findmine

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/** Keeps the scan alive with the screen off: a visible notification plus a CPU wake lock. The scan itself runs in MainActivity. */
class ScanService : Service() {
    private var lock: PowerManager.WakeLock? = null
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, flags: Int, id: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("scan", "Scanning", NotificationManager.IMPORTANCE_LOW))
        val done = i?.getIntExtra("done", 0) ?: 0; val total = i?.getIntExtra("total", 0) ?: 0
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "scan").setSmallIcon(R.drawable.ic_find).setContentTitle("Looking through your photos")
            .setContentText(if (total > 0) "$done of $total done" else "Getting ready").setProgress(total, done, total == 0)
            .setOngoing(true).setOnlyAlertOnce(true).setContentIntent(open).build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC) else startForeground(1, n)
        if (lock == null) lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "findmine:scan").apply { acquire(6 * 60 * 60 * 1000L) }
        return START_NOT_STICKY
    }

    override fun onDestroy() { lock?.takeIf { it.isHeld }?.release(); super.onDestroy() }
}
