package com.ameel.app

import android.Manifest
import android.app.*
import android.content.*
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.*
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Settings
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.view.Gravity
import android.widget.*
import kotlin.concurrent.thread

object Saver {
    @Synchronized
    fun normalize(raw: String): String? {
        var d = raw.filter { it.isDigit() }
        if (d.startsWith("00967")) d = d.substring(5)
        if (d.startsWith("967") && d.length == 12) d = d.substring(3)
        if (d.length < 7 || d.length > 15) return null
        if (d.all { it == d[0] }) return null
        return d
    }

    private fun existing(ctx: Context): Pair<MutableSet<String>, Int> {
        val nums = mutableSetOf<String>()
        var maxClient = 0
        try {
            ctx.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ), null, null, null
            )?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(0) ?: ""
                    normalize(c.getString(1) ?: "")?.let { nums.add(it) }
                    if (name.startsWith("عميل"))
                        name.filter { it.isDigit() }.toIntOrNull()?.let {
                            if (it > maxClient) maxClient = it
                        }
                }
            }
        } catch (e: Exception) {}
        return nums to maxClient
    }

    @Synchronized
    fun saveAll(ctx: Context, raws: Collection<String>): Int {
        if (ctx.checkSelfPermission(Manifest.permission.WRITE_CONTACTS)
            != PackageManager.PERMISSION_GRANTED) return 0
        val (nums, start) = existing(ctx)
        var counter = start
        var saved = 0
        for (raw in raws) {
            val num = normalize(raw) ?: continue
            if (num in nums) continue
            counter++
            try {
                val ops = arrayListOf(
                    ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                        .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
                        .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null).build(),
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                        .withValue(
                            ContactsContract.Data.MIMETYPE,
                            ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE
                        )
                        .withValue(
                            ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME,
                            "عميل $counter"
                        ).build(),
                    ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                        .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                        .withValue(
                            ContactsContract.Data.MIMETYPE,
                            ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE
                        )
                        .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, num)
                        .withValue(
                            ContactsContract.CommonDataKinds.Phone.TYPE,
                            ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
                        ).build()
                )
                ctx.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
                nums.add(num); saved++
            } catch (e: Exception) { counter-- }
        }
        if (saved > 0) {
            val p = ctx.getSharedPreferences("ameel", Context.MODE_PRIVATE)
            p.edit().putInt("total", p.getInt("total", 0) + saved)
                .putInt("last", counter).apply()
        }
        return saved
    }

    fun scanOld(ctx: Context): Int {
        val found = mutableListOf<String>()
        try {
            ctx.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER), null, null, null
            )?.use { c ->
                while (c.moveToNext()) c.getString(0)?.let { found.add(it) }
            }
        } catch (e: Exception) {}
        try {
            ctx.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf(Telephony.Sms.ADDRESS), null, null, null
            )?.use { c ->
                while (c.moveToNext()) c.getString(0)?.let { found.add(it) }
            }
        } catch (e: Exception) {}
        return saveAll(ctx, found)
    }
}

class WatchService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val loop = object : Runnable {
        override fun run() {
            thread { Saver.scanOld(this@WatchService) }
            handler.postDelayed(this, 60000)
        }
    }
    override fun onBind(i: Intent?) = null
    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel("ameel", "حفظ العملاء", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val b = if (Build.VERSION.SDK_INT >= 26)
            Notification.Builder(this, "ameel") else Notification.Builder(this)
        val notif = b.setContentTitle("حفظ العملاء")
            .setContentText("ألقط أي رقم جديد وأحفظه")
            .setSmallIcon(android.R.drawable.ic_menu_call).build()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(1, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(1, notif)
        handler.post(loop)
    }
    override fun onStartCommand(i: Intent?, f: Int, id: Int) = START_STICKY
    override fun onDestroy() { handler.removeCallbacks(loop); super.onDestroy() }
}

class SmsReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val msgs = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        val nums = msgs.mapNotNull { it.originatingAddress }
        thread { Saver.saveAll(ctx, nums) }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val i = Intent(ctx, WatchService::class.java)
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i)
        else ctx.startService(i)
    }
}

class NotifListener : NotificationListenerService() {
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val pkg = sbn?.packageName ?: return
        if (pkg != "com.whatsapp" && pkg != "com.whatsapp.w4b") return
        val ex = sbn.notification.extras
        val title = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: return
        val phone = Regex("\\+?[0-9][0-9 \\-]{6,}[0-9]").find(title)?.value ?: return
        thread { Saver.saveAll(this, listOf(phone)) }
    }
}

class MainActivity : Activity() {
    private lateinit var text: TextView
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val layout = LinearLayout(this)
        layout.orientation = LinearLayout.VERTICAL
        layout.gravity = Gravity.CENTER
        layout.setPadding(40, 40, 40, 40)
        text = TextView(this)
        text.textSize = 22f
        text.gravity = Gravity.CENTER
        val start = Button(this)
        start.text = "تشغيل الحفظ التلقائي"
        start.textSize = 22f
        start.setOnClickListener {
            val perms = mutableListOf(
                Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS,
                Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_SMS,
                Manifest.permission.RECEIVE_SMS, Manifest.permission.READ_PHONE_STATE
            )
            if (Build.VERSION.SDK_INT >= 33) perms.add(Manifest.permission.POST_NOTIFICATIONS)
            requestPermissions(perms.toTypedArray(), 1)
            val i = Intent(this, WatchService::class.java)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(i) else startService(i)
            text.text = "اشتغل، جاري مسح المكالمات والرسايل القديمة وحفظ الجديد"
            thread {
                val n = Saver.scanOld(this)
                runOnUiThread { text.text = "تم، حفظت $n رقم جديد\nوالجديد بينحفظ لحاله" }
            }
        }
        val notifBtn = Button(this)
        notifBtn.text = "تفعيل لقط الواتساب من الإشعارات"
        notifBtn.textSize = 20f
        notifBtn.setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }
        val stop = Button(this)
        stop.text = "إيقاف"
        stop.setOnClickListener {
            stopService(Intent(this, WatchService::class.java))
            text.text = "توقف، والأرقام المحفوظة باقية ما انمسحت"
        }
        layout.addView(text); layout.addView(start)
        layout.addView(notifBtn); layout.addView(stop)
        setContentView(layout)
        refresh()
    }
    override fun onResume() { super.onResume(); if (::text.isInitialized) refresh() }
    private fun refresh() {
        val p = getSharedPreferences("ameel", MODE_PRIVATE)
        text.text = "حفظ العملاء\nآخر عميل: ${p.getInt("last", 0)}\n" +
            "اضغط تشغيل ووافق على كل الأذونات"
    }
}
