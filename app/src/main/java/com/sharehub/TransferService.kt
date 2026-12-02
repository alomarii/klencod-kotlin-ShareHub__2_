package com.sharehub

import android.app.*
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder

/** Foreground service: keeps the group alive while the app is in the background. */
class TransferService : Service() {
    override fun onBind(i: Intent?): IBinder? = null

    override fun onStartCommand(i: Intent?, f: Int, s: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("hub", "ShareHub", NotificationManager.IMPORTANCE_LOW))
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, "hub")
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentTitle("ShareHub")
            .setContentText(if (Hub.quick) "اتصال سريع نشط" else if (Hub.groupName.isEmpty()) "جارٍ البحث عن مجموعات…" else "المجموعة «${Hub.groupName}» نشطة")
            .setContentIntent(pi).setOngoing(true).build()
        startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        return START_NOT_STICKY
    }
}
