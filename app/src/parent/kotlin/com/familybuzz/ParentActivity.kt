package com.familybuzz

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.widget.CheckBox
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.widget.ToggleButton
import org.json.JSONArray
import org.json.JSONObject
import java.text.DateFormat
import java.util.Calendar
import java.util.Date

class ParentActivity : Activity() {

    private lateinit var kidsBox: LinearLayout
    private lateinit var msgInput: EditText
    private lateinit var levelGroup: RadioGroup
    private lateinit var historyBox: LinearLayout
    private lateinit var schedulesBox: LinearLayout
    private lateinit var fromLabel: android.widget.TextView

    private lateinit var selected: MutableSet<String>
    private val handler = Handler(Looper.getMainLooper())
    private var pollUntil = 0L

    private val quickPhrases = listOf(
        "Dinner's ready!",
        "Come here please",
        "Call me now",
        "Time to put it away",
        "Time for bed",
        "We're leaving in 5",
        "Check your messages",
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        selected = Sender.selected(this)
        buildUi()
        renderKids()
        renderHistory()
        Scheduler.armAll(this) // in case the phone or app was restarted
        if (myName().isBlank()) editName()
    }

    override fun onResume() {
        super.onResume()
        renderHistory() // a widget or schedule may have sent something while we were away
        renderSchedules()
        refreshAcks()
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacksAndMessages(null)
    }

    // ---------------- UI ----------------

    private fun buildUi() {
        val root = vbox()

        fromLabel = label("", 15f)
        root.add(hbox().apply {
            gravity = Gravity.CENTER_VERTICAL
            add(fromLabel, 1f)
            add(button("Change") { editName() })
        })
        updateFromLabel()

        root.add(section("Send to"))
        kidsBox = vbox(0)
        root.add(kidsBox)
        root.add(button("+ Add a kid's phone or PC") { addKid() })

        root.add(section("Message"))
        val chips = hbox()
        quickPhrases.forEach { p -> chips.add(button(p) { msgInput.setText(p); msgInput.setSelection(p.length) }) }
        root.add(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(chips) })
        msgInput = EditText(this).apply {
            hint = "Type a message…"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 2
        }
        root.add(msgInput)

        root.add(section("How loud"))
        levelGroup = RadioGroup(this)
        val levels = listOf(
            Triple(1, "Gentle", "Pop-up and a short vibration"),
            Triple(2, "Loud", "Alarm sound for 10 seconds, even on silent"),
            Triple(3, "Take over the screen", "Full-screen alarm until they tap \"Got it\""),
        )
        levels.forEach { (id, title, desc) ->
            levelGroup.addView(RadioButton(this).apply {
                this.id = id
                text = "$title — $desc"
                textSize = 15f
                setPadding(dp(8), dp(6), 0, dp(6))
            })
        }
        levelGroup.check(store().getInt("lastLevel", 2))
        root.add(levelGroup)

        root.add(hbox().apply {
            add(button("Send") { send() }.apply {
                textSize = 18f
                setPadding(0, dp(14), 0, dp(14))
            }, 2f)
            add(button("Schedule…") { openScheduler() }.apply {
                textSize = 16f
                setPadding(0, dp(14), 0, dp(14))
            }, 1f)
        })

        root.add(section("Scheduled"))
        schedulesBox = vbox(0)
        root.add(schedulesBox)

        root.add(section("Recent"))
        historyBox = vbox(0)
        root.add(historyBox)

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun updateFromLabel() {
        val n = myName()
        fromLabel.text = if (n.isBlank()) "Sending as: (set your name)" else "Sending as: $n"
    }

    private fun renderKids() {
        kidsBox.removeAllViews()
        val list = kids()
        if (list.isEmpty()) {
            kidsBox.add(label("Nothing added yet. Install the Buzz app on a kid's phone (or Family Buzz on a PC), then add the code it shows.", 14f).apply { alpha = 0.7f })
            return
        }
        list.forEach { kid ->
            kidsBox.add(CheckBox(this).apply {
                text = kid.name
                textSize = 17f
                isChecked = kid.topic in selected
                setOnCheckedChangeListener { _, checked ->
                    if (checked) selected.add(kid.topic) else selected.remove(kid.topic)
                    Sender.saveSelected(this@ParentActivity, selected)
                }
                setOnLongClickListener { removeKid(kid); true }
            })
        }
        kidsBox.add(label("Long-press a name to remove it.", 12f).apply { alpha = 0.5f })
    }

    private fun renderHistory() {
        historyBox.removeAllViews()
        val h = history()
        if (h.length() == 0) {
            historyBox.add(label("Nothing sent yet.", 14f).apply { alpha = 0.6f })
            return
        }
        val tf = DateFormat.getTimeInstance(DateFormat.SHORT)
        for (i in 0 until h.length()) {
            val e = h.getJSONObject(i)
            val ackAt = e.optLong("ackAt", 0)
            val status = when {
                ackAt > 0 -> "✓ Seen at ${tf.format(Date(ackAt))}"
                !e.optBoolean("ok", true) -> "✗ Didn't send — check your internet"
                else -> "… Waiting for them to tap \"Got it\""
            }
            historyBox.add(vbox(0).apply {
                setPadding(0, dp(6), 0, dp(6))
                add(label("${e.optString("kid")} · ${tf.format(Date(e.optLong("at")))}", 13f, true))
                add(label(e.optString("text"), 15f))
                add(label(status, 13f).apply { alpha = 0.75f })
            })
        }
    }

    // ---------------- Actions ----------------

    /** Checks the form; returns (targets, text, level) or null after telling the user what's missing. */
    private fun readForm(): Triple<List<Sender.Kid>, String, String>? {
        val text = msgInput.text.toString().trim()
        val targets = kids().filter { it.topic in selected }
        if (targets.isEmpty()) { toast("Pick at least one kid"); return null }
        if (text.isEmpty()) { toast("Type a message or tap a quick phrase"); return null }
        val level = when (levelGroup.checkedRadioButtonId) {
            1 -> Buzz.GENTLE
            3 -> Buzz.TAKEOVER
            else -> Buzz.LOUD
        }
        store().edit().putInt("lastLevel", levelGroup.checkedRadioButtonId).apply()
        return Triple(targets, text, level)
    }

    private fun send() {
        val (targets, text, level) = readForm() ?: return
        val app = applicationContext
        Thread {
            val (_, failed) = Sender.send(app, targets, text, level)
            runOnUiThread {
                renderHistory()
                if (failed == 0) {
                    toast("Sent")
                    msgInput.setText("")
                } else toast("Couldn't reach $failed phone(s). Check your internet.")
                pollUntil = System.currentTimeMillis() + 120_000
                scheduleAckPoll()
            }
        }.start()
    }

    // ---------------- Scheduling ----------------

    private fun openScheduler() {
        val (targets, text, level) = readForm() ?: return
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            // Only used to tell you when a scheduled message went out.
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }

        val start = Calendar.getInstance().apply {
            add(Calendar.MINUTE, 35)
            set(Calendar.MINUTE, get(Calendar.MINUTE) / 5 * 5)
        }
        var hour = start.get(Calendar.HOUR_OF_DAY)
        var minute = start.get(Calendar.MINUTE)
        var days = 0
        var pickedDate: Calendar? = null // for one-offs; null = the next time that clock time comes round
        val tf = DateFormat.getTimeInstance(DateFormat.SHORT)

        fun onceAt(): Long {
            val c = (pickedDate?.clone() as Calendar?) ?: Calendar.getInstance()
            c.set(Calendar.HOUR_OF_DAY, hour); c.set(Calendar.MINUTE, minute)
            c.set(Calendar.SECOND, 0); c.set(Calendar.MILLISECOND, 0)
            if (pickedDate == null && c.timeInMillis <= System.currentTimeMillis()) c.add(Calendar.DAY_OF_YEAR, 1)
            return c.timeInMillis
        }
        fun build(id: Int) = Schedule(id, text, level, targets, hour, minute, days, if (days == 0) onceAt() else 0L)

        val box = vbox(20)
        box.add(label("\"$text\"", 17f, true))
        box.add(label("To ${targets.joinToString { it.name }}", 14f).apply { alpha = 0.75f })

        val timeBtn = button("") {}
        val dateBtn = button("") {}
        val summary = label("", 14f).apply { setPadding(0, dp(12), 0, 0) }
        val dayOrder = listOf(Calendar.SUNDAY to "S", Calendar.MONDAY to "M", Calendar.TUESDAY to "T",
            Calendar.WEDNESDAY to "W", Calendar.THURSDAY to "T", Calendar.FRIDAY to "F", Calendar.SATURDAY to "S")
        val toggles = mutableListOf<ToggleButton>()

        fun refresh() {
            val c = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, minute) }
            timeBtn.text = "Time: ${tf.format(c.time)}"
            dateBtn.visibility = if (days == 0) android.view.View.VISIBLE else android.view.View.GONE
            val next = build(0).nextAfter(System.currentTimeMillis())
            dateBtn.text = "Day: " + Scheduler.describeWhen(onceAt()).substringBefore(" at ")
            toggles.forEachIndexed { i, t -> t.isChecked = days and (1 shl dayOrder[i].first) != 0 }
            summary.text = when {
                next == null -> "⚠️ That time has already passed."
                days == 0 -> "Sends once: ${Scheduler.describeWhen(next)}"
                else -> "Repeats ${Scheduler.describeDays(days).lowercase()}. First one: ${Scheduler.describeWhen(next)}"
            }
        }

        timeBtn.setOnClickListener {
            TimePickerDialog(this, { _, h, m -> hour = h; minute = m; refresh() }, hour, minute,
                android.text.format.DateFormat.is24HourFormat(this)).show()
        }
        dateBtn.setOnClickListener {
            val c = Calendar.getInstance().apply { timeInMillis = onceAt() }
            DatePickerDialog(this, { _, y, mo, d ->
                pickedDate = Calendar.getInstance().apply { set(y, mo, d) }
                refresh()
            }, c.get(Calendar.YEAR), c.get(Calendar.MONTH), c.get(Calendar.DAY_OF_MONTH)).apply {
                datePicker.minDate = System.currentTimeMillis() - 1000
            }.show()
        }
        box.add(timeBtn)

        box.add(section("Repeat"))
        box.add(hbox().apply {
            listOf("Once" to 0, "Weekdays" to Schedule.WEEKDAYS, "Every day" to Schedule.EVERY_DAY).forEach { (name, mask) ->
                add(button(name) { days = mask; refresh() }, 1f)
            }
        })
        box.add(hbox().apply {
            dayOrder.forEach { (day, letter) ->
                val t = ToggleButton(this@ParentActivity).apply {
                    textOn = letter; textOff = letter; this.text = letter
                    minWidth = 0; minimumWidth = 0
                    setPadding(0, 0, 0, 0)
                    setOnClickListener { days = days xor (1 shl day); refresh() }
                }
                toggles.add(t)
                add(t, 1f)
            }
        })
        box.add(label("Tap days to choose your own, e.g. school nights. None = just once.", 12f).apply { alpha = 0.6f })
        box.add(dateBtn)
        box.add(summary)
        refresh()

        val dlg = AlertDialog.Builder(this)
            .setTitle("Schedule message")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Schedule", null)
            .setNegativeButton("Cancel", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val s = build(Scheduler.newId(this))
                if (s.nextAfter(System.currentTimeMillis()) == null) {
                    toast("That time has already passed")
                    return@setOnClickListener
                }
                Scheduler.add(this, s)
                msgInput.setText("")
                renderSchedules()
                toast("Scheduled – ${Scheduler.describeWhen(s.nextAfter(System.currentTimeMillis())!!)}")
                dlg.dismiss()
            }
        }
        dlg.show()
    }

    private fun renderSchedules() {
        schedulesBox.removeAllViews()
        val now = System.currentTimeMillis()
        val list = Scheduler.all(this).mapNotNull { s -> s.nextAfter(now)?.let { s to it } }.sortedBy { it.second }
        if (list.isEmpty()) {
            schedulesBox.add(label("Nothing scheduled. Write a message above and tap Schedule…", 14f).apply { alpha = 0.6f })
            return
        }
        val icon = mapOf(Buzz.GENTLE to "🔔", Buzz.LOUD to "📣", Buzz.TAKEOVER to "🚨")
        list.forEach { (s, next) ->
            schedulesBox.add(vbox(0).apply {
                setPadding(0, dp(6), 0, dp(6))
                add(label("${Scheduler.describeWhen(next)} · ${Scheduler.describeDays(s.days)}", 13f, true))
                add(label("${icon[s.level] ?: "📣"} ${s.text}", 15f))
                add(label("To ${s.targets.joinToString { it.name }}", 13f).apply { alpha = 0.75f })
                isClickable = true
                setOnClickListener {
                    AlertDialog.Builder(this@ParentActivity)
                        .setTitle("\"${s.text}\"")
                        .setMessage("${Scheduler.describeDays(s.days)} · next ${Scheduler.describeWhen(next)}\nTo ${s.targets.joinToString { it.name }}")
                        .setPositiveButton("Delete") { _, _ -> Scheduler.remove(this@ParentActivity, s.id); renderSchedules() }
                        .setNegativeButton("Keep", null)
                        .show()
                }
            })
        }
        schedulesBox.add(label("Tap one to delete it.", 12f).apply { alpha = 0.5f })
    }

    private fun scheduleAckPoll() {
        handler.removeCallbacksAndMessages(null)
        if (System.currentTimeMillis() > pollUntil) return
        handler.postDelayed({ refreshAcks(); scheduleAckPoll() }, 8_000)
    }

    /** Looks for "Got it" replies from kids' phones and marks messages as seen. */
    private fun refreshAcks() {
        val h = history()
        val topics = (0 until h.length()).map { h.getJSONObject(it) }
            .filter { it.optLong("ackAt", 0) == 0L && it.optBoolean("ok", true) }
            .map { it.optString("topic") }.toSet()
        if (topics.isEmpty()) return
        Thread {
            val acks = mutableMapOf<String, Long>()
            topics.forEach { t ->
                Ntfy.poll(Ntfy.ackTopic(t), "12h").forEach { m ->
                    try {
                        val o = JSONObject(m.optString("message"))
                        acks[o.getString("ack")] = o.optLong("at", m.optLong("time") * 1000)
                    } catch (_: Exception) {}
                }
            }
            if (acks.isEmpty()) return@Thread
            runOnUiThread {
                val cur = history()
                var changed = false
                for (i in 0 until cur.length()) {
                    val e = cur.getJSONObject(i)
                    val at = acks[e.optString("mid")]
                    if (at != null && e.optLong("ackAt", 0) == 0L) { e.put("ackAt", at); changed = true }
                }
                if (changed) { saveHistory(cur); renderHistory() }
            }
        }.start()
    }

    private fun addKid() {
        val box = vbox(20)
        val name = EditText(this).apply { hint = "Name (e.g. Emma or Emma's PC)"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS }
        val code = EditText(this).apply { hint = "Code from their Buzz app or PC (fam-…)"; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD }
        clipboardCode()?.let { code.setText(it) }
        box.add(name); box.add(code)
        box.add(label("Tip: on the kid's phone, tap Share code and send it to yourself, then copy it here.", 13f).apply { alpha = 0.7f })
        AlertDialog.Builder(this)
            .setTitle("Add a phone or PC")
            .setView(box)
            .setPositiveButton("Add") { _, _ ->
                val n = name.text.toString().trim()
                val c = Ids.CODE_REGEX.find(code.text.toString().trim().lowercase())?.value
                when {
                    n.isEmpty() -> toast("Enter a name")
                    c == null -> toast("That code doesn't look right. It starts with fam-")
                    else -> {
                        val list = kids().filter { it.topic != c } + Sender.Kid(n, c)
                        saveKids(list)
                        selected.add(c)
                        Sender.saveSelected(this, selected)
                        renderKids()
                        toast("Added $n")
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun removeKid(kid: Sender.Kid) {
        AlertDialog.Builder(this)
            .setTitle("Remove ${kid.name}?")
            .setMessage("You can add them back later with the code from their phone.")
            .setPositiveButton("Remove") { _, _ ->
                saveKids(kids().filter { it.topic != kid.topic })
                selected.remove(kid.topic)
                Sender.saveSelected(this, selected)
                renderKids()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun editName() {
        val input = EditText(this).apply {
            hint = "e.g. Dad"
            setText(myName())
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        }
        AlertDialog.Builder(this)
            .setTitle("Your name")
            .setMessage("The kids will see this on each message.")
            .setView(vbox(20).apply { add(input) })
            .setPositiveButton("Save") { _, _ ->
                store().edit().putString("myName", input.text.toString().trim()).apply()
                updateFromLabel()
            }
            .show()
    }

    // ---------------- Storage ----------------

    private fun myName() = store().getString("myName", "") ?: ""

    private fun kids() = Sender.kids(this)
    private fun saveKids(list: List<Sender.Kid>) = Sender.saveKids(this, list)

    private fun history() = JSONArray(store().getString("history", "[]"))
    private fun saveHistory(a: JSONArray) = store().edit().putString("history", a.toString()).apply()

    private fun clipboardCode(): String? = try {
        val cm = getSystemService(ClipboardManager::class.java)!!
        val t = cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()?.lowercase() ?: ""
        Ids.CODE_REGEX.find(t)?.value
    } catch (e: Exception) { null }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
