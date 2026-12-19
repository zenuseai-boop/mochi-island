package com.apex.island

import android.app.Notification
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class NotifListener : NotificationListenerService() {
    private var lastSig = ""
    private var lastAt = 0L

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        S.init(this)
        if (!S.bool("enabled", false) || !S.bool("notif")) return
        val n = sbn.notification
        if ((n.flags and (Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_ONGOING_EVENT)) != 0) return

        val brand = Brands.byPkg[sbn.packageName]
        if (brand != null) {
            if (!S.bool(brand.pref)) return
        } else if (!S.bool("other", false) || sbn.packageName == packageName) return

        val e = n.extras
        val title = e.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = (e.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: e.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        if (title.isBlank() && text.isBlank()) return

        // chat apps re-post the same notification several times: show it once
        val sig = sbn.key + "|" + text
        val now = SystemClock.uptimeMillis()
        if (sig == lastSig && now - lastAt < 1500) return
        lastSig = sig; lastAt = now

        val pm = packageManager
        val avatar = runCatching { n.getLargeIcon()?.loadDrawable(this) }.getOrNull()
        val appName = brand?.key ?: runCatching { pm.getApplicationLabel(pm.getApplicationInfo(sbn.packageName, 0)).toString() }
            .getOrDefault(sbn.packageName)
        val badge = if (brand == null) runCatching { pm.getApplicationIcon(sbn.packageName) }.getOrNull() else null

        IslandService.post(this, Item(appName, title, text, avatar, brand, badge, sbn.postTime, n.contentIntent))
    }
}
