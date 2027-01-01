package com.familybuzz

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Sending shared by the app, the home-screen widgets and scheduled messages. */
object Sender {
    data class Kid(val name: String, val topic: String)

    fun kids(ctx: Context): List<Kid> {
        val arr = JSONArray(ctx.store().getString("kids", "[]"))
        return (0 until arr.length()).map { arr.getJSONObject(it) }.map { Kid(it.getString("name"), it.getString("topic")) }
    }

    fun saveKids(ctx: Context, list: List<Kid>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("name", it.name).put("topic", it.topic)) }
        ctx.store().edit().putString("kids", arr.toString()).apply()
    }

    // ---- Who was ticked last time, remembered between launches ----

    /** The ticked kids' codes. Before anything is saved, everyone is ticked. */
    fun selected(ctx: Context): MutableSet<String> {
        val raw = ctx.store().getString("selected", null) ?: return kids(ctx).map { it.topic }.toMutableSet()
        val arr = JSONArray(raw)
        return (0 until arr.length()).map { arr.getString(it) }.toMutableSet()
    }

    fun saveSelected(ctx: Context, topics: Set<String>) {
        ctx.store().edit().putString("selected", JSONArray(topics.toList()).toString()).apply()
    }

    fun sendToAll(ctx: Context, text: String, level: String): Pair<Int, Int> = send(ctx, kids(ctx), text, level)

    /**
     * Blocking. Sends to each target, records it under Recent and returns (sent to, failed).
     * With retry, a failed send is tried once more a few seconds later (used by schedules,
     * which fire when the phone may only just be waking up).
     */
    @Synchronized
    fun send(ctx: Context, targets: List<Kid>, text: String, level: String, retry: Boolean = false): Pair<Int, Int> {
        val from = (ctx.store().getString("myName", "") ?: "").ifBlank { "Parent" }
        val now = System.currentTimeMillis()
        val results = targets.map { kid ->
            val b = Buzz(Ids.random(12), from, text, level, now)
            Triple(kid, b, Ntfy.publish(kid.topic, b.toJson()))
        }.toMutableList()
        if (retry && results.any { !it.third }) {
            try { Thread.sleep(5_000) } catch (_: InterruptedException) {}
            for (i in results.indices) {
                val (kid, b, ok) = results[i]
                if (!ok) results[i] = Triple(kid, b, Ntfy.publish(kid.topic, b.toJson()))
            }
        }
        val fresh = JSONArray()
        results.forEach { (kid, b, ok) ->
            fresh.put(JSONObject().put("mid", b.id).put("kid", kid.name).put("topic", kid.topic)
                .put("text", text).put("at", now).put("ok", ok))
        }
        val old = JSONArray(ctx.store().getString("history", "[]"))
        for (i in 0 until minOf(old.length(), 30)) fresh.put(old.getJSONObject(i))
        ctx.store().edit().putString("history", fresh.toString()).apply()
        return results.size to results.count { !it.third }
    }
}
