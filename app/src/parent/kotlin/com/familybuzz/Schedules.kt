package com.familybuzz

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * A message set to go out later.
 * days: bit (1 shl Calendar.DAY_OF_WEEK) for each day it repeats on; 0 means just once, at onceAt.
 */
data class Schedule(
    val id: Int,
    val text: String,
    val level: String,
    val targets: List<Sender.Kid>,
    val hour: Int,
    val minute: Int,
    val days: Int,
    val onceAt: Long,
) {
    fun toJson(): JSONObject {
        val t = JSONArray()
        targets.forEach { t.put(JSONObject().put("name", it.name).put("topic", it.topic)) }
        return JSONObject().put("id", id).put("text", text).put("level", level).put("targets", t)
            .put("hour", hour).put("minute", minute).put("days", days).put("onceAt", onceAt)
    }

    /** The next time this should fire after [now], or null if a one-off is already past. */
    fun nextAfter(now: Long): Long? {
        if (days == 0) return onceAt.takeIf { it > now }
        val c = Calendar.getInstance().apply { timeInMillis = now }
        for (d in 0..7) {
            val t = Calendar.getInstance().apply {
                timeInMillis = now
                add(Calendar.DAY_OF_YEAR, d)
                set(Calendar.HOUR_OF_DAY, hour)
                set(Calendar.MINUTE, minute)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            if (t.timeInMillis > c.timeInMillis && days and (1 shl t.get(Calendar.DAY_OF_WEEK)) != 0) return t.timeInMillis
        }
        return null
    }

    companion object {
        fun fromJson(o: JSONObject): Schedule {
            val t = o.getJSONArray("targets")
            return Schedule(
                id = o.getInt("id"),
                text = o.getString("text"),
                level = o.optString("level", Buzz.LOUD),
                targets = (0 until t.length()).map { t.getJSONObject(it) }.map { Sender.Kid(it.getString("name"), it.getString("topic")) },
                hour = o.getInt("hour"),
                minute = o.getInt("minute"),
                days = o.optInt("days", 0),
                onceAt = o.optLong("onceAt", 0),
            )
        }

        val WEEKDAYS = listOf(Calendar.MONDAY, Calendar.TUESDAY, Calendar.WEDNESDAY, Calendar.THURSDAY, Calendar.FRIDAY)
            .fold(0) { acc, d -> acc or (1 shl d) }
        val EVERY_DAY = (Calendar.SUNDAY..Calendar.SATURDAY).fold(0) { acc, d -> acc or (1 shl d) }
        val WEEKENDS = (1 shl Calendar.SATURDAY) or (1 shl Calendar.SUNDAY)
    }
}

object Scheduler {
    private const val CHANNEL = "scheduled"

    fun all(ctx: Context): List<Schedule> {
        val arr = JSONArray(ctx.store().getString("schedules", "[]"))
        return (0 until arr.length()).mapNotNull {
            try { Schedule.fromJson(arr.getJSONObject(it)) } catch (_: Exception) { null }
        }
    }

    private fun saveAll(ctx: Context, list: List<Schedule>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        ctx.store().edit().putString("schedules", arr.toString()).commit()
    }

    fun newId(ctx: Context): Int {
        val p = ctx.store()
        val id = p.getInt("nextScheduleId", 1)
        p.edit().putInt("nextScheduleId", id + 1).apply()
        return id
    }

    @Synchronized
    fun add(ctx: Context, s: Schedule) {
        saveAll(ctx, all(ctx).filter { it.id != s.id } + s)
        arm(ctx, s)
    }

    @Synchronized
    fun remove(ctx: Context, id: Int) {
        saveAll(ctx, all(ctx).filter { it.id != id })
        alarms(ctx).cancel(pending(ctx, id))
    }

    /** Sets every alarm again: after a reboot, an update or a time-zone change. */
    @Synchronized
    fun armAll(ctx: Context) {
        val now = System.currentTimeMillis()
        val (live, expired) = all(ctx).partition { it.nextAfter(now) != null }
        if (expired.isNotEmpty()) saveAll(ctx, live)
        live.forEach { arm(ctx, it) }
    }

    private fun alarms(ctx: Context) = ctx.getSystemService(AlarmManager::class.java)!!

    private fun pending(ctx: Context, id: Int): PendingIntent {
        val i = Intent(ctx, ScheduleReceiver::class.java).putExtra("id", id)
        return PendingIntent.getBroadcast(ctx, id, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun arm(ctx: Context, s: Schedule) {
        val at = s.nextAfter(System.currentTimeMillis()) ?: return
        val am = alarms(ctx)
        val pi = pending(ctx, s.id)
        val exactOk = Build.VERSION.SDK_INT < 31 || am.canScheduleExactAlarms()
        if (exactOk) am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        else am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
    }

    /** Called when an alarm goes off. Blocking. */
    fun fire(ctx: Context, id: Int) {
        val s = synchronized(this) { all(ctx).firstOrNull { it.id == id } } ?: return
        // Drop anyone who has since been removed from the app, and pick up renames.
        val current = Sender.kids(ctx).associateBy { it.topic }
        val targets = s.targets.mapNotNull { current[it.topic] }
        val (count, failed) = if (targets.isEmpty()) 0 to 0 else Sender.send(ctx, targets, s.text, s.level, retry = true)

        synchronized(this) {
            if (s.days == 0) saveAll(ctx, all(ctx).filter { it.id != id }) else arm(ctx, s)
        }
        val body = when {
            targets.isEmpty() -> "Nobody to send to – the kids on it were removed."
            failed == 0 -> "Sent to ${targets.joinToString { it.name }}"
            else -> "Couldn't reach $failed of $count – check your internet."
        }
        note(ctx, id, "\"${s.text}\"", body)
    }

    private fun note(ctx: Context, id: Int, title: String, body: String) {
        try {
            val nm = ctx.getSystemService(NotificationManager::class.java)!!
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "Scheduled messages sent", NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(ctx, 0, Intent(ctx, ParentActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            nm.notify(10_000 + id, Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(R.drawable.ic_bell)
                .setContentTitle(title)
                .setContentText(body)
                .setContentIntent(open)
                .setAutoCancel(true)
                .build())
        } catch (_: Exception) {}
    }

    // ---- Wording for the app ----

    fun describeDays(days: Int): String {
        if (days == 0) return "Once"
        if (days == Schedule.EVERY_DAY) return "Every day"
        if (days == Schedule.WEEKDAYS) return "Weekdays"
        if (days == Schedule.WEEKENDS) return "Weekends"
        val names = listOf(Calendar.SUNDAY to "Sun", Calendar.MONDAY to "Mon", Calendar.TUESDAY to "Tue",
            Calendar.WEDNESDAY to "Wed", Calendar.THURSDAY to "Thu", Calendar.FRIDAY to "Fri", Calendar.SATURDAY to "Sat")
        return names.filter { days and (1 shl it.first) != 0 }.joinToString(", ") { it.second }
    }

    fun describeWhen(at: Long): String {
        val now = Calendar.getInstance()
        val t = Calendar.getInstance().apply { timeInMillis = at }
        val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(t.time)
        fun midnight(c: Calendar) = (c.clone() as Calendar).apply {
            set(Calendar.HOUR_OF_DAY, 12); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val dayDiff = Math.round((midnight(t) - midnight(now)) / 86_400_000.0).toInt()
        val day = when (dayDiff) {
            0 -> "Today"
            1 -> "Tomorrow"
            else -> SimpleDateFormat("EEE, MMM d", Locale.getDefault()).format(t.time)
        }
        return "$day at $time"
    }
}

/** An alarm for a scheduled message went off. */
class ScheduleReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getIntExtra("id", -1)
        if (id < 0) return
        val done = goAsync()
        val app = ctx.applicationContext
        Thread {
            try { Scheduler.fire(app, id) } finally { done.finish() }
        }.start()
    }
}

/** Alarms are wiped on reboot, so set them again. Also after an update or a clock change. */
class ScheduleBootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        Scheduler.armAll(ctx.applicationContext)
    }
}
