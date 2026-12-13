package com.example.soop

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.*
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.health.connect.AggregateRecordsRequest
import android.health.connect.AggregateRecordsResponse
import android.health.connect.HealthConnectException
import android.health.connect.HealthConnectManager
import android.health.connect.InsertRecordsResponse
import android.health.connect.ReadRecordsRequestUsingFilters
import android.health.connect.ReadRecordsResponse
import android.health.connect.TimeInstantRangeFilter
import android.health.connect.datatypes.*
import android.health.connect.datatypes.Metadata
import android.health.connect.datatypes.Record
import android.health.connect.datatypes.units.Length
import android.health.connect.datatypes.units.Mass
import android.os.Build
import android.os.Bundle
import android.os.OutcomeReceiver
import android.util.Log
import android.text.InputType
import android.widget.EditText
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import java.util.UUID

private const val BAND_MAC = "07:81:00:00:42:BC"

private fun uuid16(id: String) = UUID.fromString("0000$id-0000-1000-8000-00805f9b34fb")
private val HR_SERVICE = uuid16("180d")
private val HR_MEASUREMENT = uuid16("2a37")
private val BAND_BATTERY_SERVICE_UUID = uuid16("180f")
private val BAND_BATTERY_LEVEL_UUID = uuid16("2a19")
private val CCCD = uuid16("2902")

private val HEALTH_PERMISSIONS = listOf(
    "READ_STEPS", "READ_DISTANCE", "READ_EXERCISE", "READ_SLEEP",
    "READ_WEIGHT", "READ_HEIGHT", "WRITE_WEIGHT", "WRITE_HEIGHT", "WRITE_EXERCISE"
).map { "android.permission.health.$it" }

@SuppressLint("MissingPermission")
class MainActivity : Activity() {
    private lateinit var battery: TextView
    private val batteryHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val batteryPoll = object : Runnable {
        override fun run() {
            gatt?.let { readBattery(it) }
            batteryHandler.postDelayed(this, 60000L)
        }
    }
    private lateinit var status: TextView
    private lateinit var value: TextView
    private lateinit var stats: TextView
    private lateinit var graph: GraphView
    private var gatt: BluetoothGatt? = null
    private val readings = mutableListOf<Int>()
    private lateinit var dashboard: ScrollView
    private lateinit var shell: LinearLayout
    private lateinit var content: android.widget.FrameLayout
    private lateinit var bmi: TextView
    private lateinit var bmiGauge: BmiGauge
    private lateinit var bmiCategory: TextView
    private lateinit var weightTrend: WeightTrend
    private lateinit var weightChange: TextView
    private lateinit var workoutRows: LinearLayout
    private var kg: Double? = null
    private var meters: Double? = null
    private var historyDays = 7
    private var todaySteps: Long? = null
    private val goalPrefs by lazy { getSharedPreferences("goals", MODE_PRIVATE) }
    private val stepGoal get() = goalPrefs.getInt("steps", 8000)
    private var detail: String? = null
    private var detailPage: LinearLayout? = null
    private val history by lazy { getSharedPreferences("heart_history", MODE_PRIVATE) }
    private lateinit var stepRing: RingView
    private lateinit var heartRing: RingView
    private lateinit var sleepPreview: LinearLayout
    private lateinit var steps: TextView
    private lateinit var distance: TextView
    private lateinit var workouts: TextView
    private lateinit var sleep: TextView
    private lateinit var weight: TextView
    private lateinit var height: TextView

    private val ink = Color.WHITE
    private val grey = Color.rgb(152, 152, 159)
    private val red = Color.rgb(232, 60, 90)

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(android.R.style.Theme_DeviceDefault_NoActionBar)
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        buildScreen()
        intent.getStringExtra("widget_detail")?.let { if (it == "Band battery") onBackPressedHome() else openHistory(it) }

        if (hasBluetooth()) connect()
        val wanted = mutableListOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.ACTIVITY_RECOGNITION)
        if (Build.VERSION.SDK_INT >= 34) wanted += HEALTH_PERMISSIONS
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    private fun hasBluetooth() = checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) ==
        PackageManager.PERMISSION_GRANTED

    override fun onResume() {
        super.onResume()
        registerWorkoutDetection()
        refreshHealth()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<String>, results: IntArray) {
        if (hasBluetooth()) {
            if (gatt == null) connect()
        } else show("Bluetooth permission denied")
        registerWorkoutDetection()
        refreshHealth()
    }

    private fun registerWorkoutDetection() {
        if (checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) != PackageManager.PERMISSION_GRANTED) return
        val prefs = getSharedPreferences("auto_workout", MODE_PRIVATE)
        val pi = android.app.PendingIntent.getBroadcast(this, 63,
            android.content.Intent(this, WorkoutReceiver::class.java),
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_MUTABLE)
        val client = com.google.android.gms.location.ActivityRecognition.getClient(this)
        if (!prefs.getBoolean("enabled", true)) { client.removeActivityTransitionUpdates(pi); return }
        val transitions = listOf(7, 8).flatMap { type -> listOf(0, 1).map { transition ->
            com.google.android.gms.location.ActivityTransition.Builder().setActivityType(type).setActivityTransition(transition).build()
        } }
        client.requestActivityTransitionUpdates(com.google.android.gms.location.ActivityTransitionRequest(transitions), pi)
            .addOnFailureListener { android.widget.Toast.makeText(this, "Workout detection registration failed", android.widget.Toast.LENGTH_SHORT).show() }
    }

    private var importingWorkout = false
    private fun importDetectedWorkout(existing: List<ExerciseSessionRecord>) {
        if (importingWorkout || checkSelfPermission("android.permission.health.WRITE_EXERCISE") != PackageManager.PERMISSION_GRANTED) return
        val manager = health() ?: return
        val prefs = getSharedPreferences("auto_workout", MODE_PRIVATE)
        val key = prefs.all.keys.firstOrNull { it.startsWith("pending_") } ?: return
        val parts = prefs.getString(key, "")!!.split(",")
        if (parts.size != 3) return
        val start = Instant.ofEpochMilli(parts[1].toLong()); val end = Instant.ofEpochMilli(parts[2].toLong())
        val type = if (parts[0] == "7") ExerciseSessionType.EXERCISE_SESSION_TYPE_WALKING else ExerciseSessionType.EXERCISE_SESSION_TYPE_RUNNING
        if (existing.any { it.startTime < end && it.endTime > start }) { prefs.edit().remove(key).apply(); importDetectedWorkout(existing); return }
        val record = ExerciseSessionRecord.Builder(Metadata.Builder().setClientRecordId(key).build(), start, end, type).build()
        importingWorkout = true
        manager.insertRecords(listOf(record), mainExecutor, object : OutcomeReceiver<InsertRecordsResponse, HealthConnectException> {
            override fun onResult(result: InsertRecordsResponse) { importingWorkout = false; prefs.edit().remove(key).apply(); refreshHealth() }
            override fun onError(error: HealthConnectException) { importingWorkout = false; android.widget.Toast.makeText(this@MainActivity, "Workout pending: could not save", android.widget.Toast.LENGTH_SHORT).show() }
        })
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun label(content: String, size: Float, color: Int, bold: Boolean = false) =
        TextView(this).apply {
            text = content
            textSize = size
            setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    private fun card(parent: LinearLayout, title: String, color: Int): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = GradientDrawable().apply {
                setColor(Color.rgb(28, 28, 30))
                cornerRadius = dp(20).toFloat()
            }
            addView(label(title, 15f, color, true))
        }
        val params = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) }
        parent.addView(box, params)
        return box
    }

    private fun buildScreen() {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(32))
        }
        page.addView(label(SimpleDateFormat("EEEE, d MMMM", Locale.getDefault()).format(Date()), 14f, grey))
        page.addView(label("Summary", 32f, ink, true))
        status = label("Starting...", 14f, grey)
        page.addView(status)
        page.addView(label("Manual sync (read-only test) ›", 16f, ink, true).apply {
            setPadding(0, dp(12), 0, dp(12))
            setOnClickListener { manualSync() }
        })
        page.addView(label("Bluetooth diagnostics ›", 16f, ink, true).apply {
            setPadding(0, dp(12), 0, dp(12))
            setOnClickListener { openBleDiagnostics() }
        })
        status.setOnClickListener {
            gatt?.close()
            if (hasBluetooth()) connect()
            else requestPermissions(arrayOf(Manifest.permission.BLUETOOTH_CONNECT), 1)
        }

        val pair = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        page.addView(pair)
        val heart = card(pair, "\u2665 Heart rate", red)
        value = label("-- bpm", 44f, ink, true)
        heartRing = RingView(this, red, "--", "bpm", false)
        heart.addView(heartRing, LinearLayout.LayoutParams(-1, dp(125)))
        heart.addView(value)
        value.visibility = View.GONE
        graph = GraphView(this, readings, red)
        heart.addView(graph, LinearLayout.LayoutParams(-1, dp(36)))
        stats = label("Min --   Avg --   Max --", 11f, grey)
        heart.addView(stats)
        heart.setOnClickListener { openHistory("Heart rate") }

        val activity = card(pair, "Steps", Color.rgb(140,222,72))
        heart.layoutParams = LinearLayout.LayoutParams(0, -1, 1f).apply { topMargin = dp(12); marginEnd = dp(5) }
        activity.layoutParams = LinearLayout.LayoutParams(0, -1, 1f).apply { topMargin = dp(12); marginStart = dp(5) }
        steps = label("--", 34f, ink, true)
        distance = label("", 14f, grey)
        stepRing = RingView(this, Color.rgb(140,222,72), "--", "/ $stepGoal", true)
        activity.addView(stepRing, LinearLayout.LayoutParams(-1, dp(125)))
        activity.addView(steps)
        steps.visibility = View.GONE
        activity.addView(distance)
        activity.setOnClickListener { openHistory("Steps") }

        battery = label("Battery: --%", 12f, grey)
        page.addView(battery, 3)
        sleep = label("Loading…", 25f, ink, true)
        card(page, "☾  Sleep  ›", Color.rgb(125, 122, 255)).apply {
            addView(sleep)
            sleepPreview = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            addView(sleepPreview)
            setOnClickListener { openHistory("Sleep") }
        }
        workouts = label("Loading…", 22f, ink, true)
        card(page, "↗  Workouts · last 7 days", Color.rgb(48,209,88)).apply {
            addView(workouts)
            workoutRows = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            addView(workoutRows)
        }
        val bodyPair = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        page.addView(bodyPair)
        val weightCard = card(bodyPair, "Weight  +", Color.rgb(100,210,255))
        weight = label("--", 24f, ink, true)
        weightCard.addView(weight)
        weightTrend = WeightTrend(this)
        weightCard.addView(weightTrend, LinearLayout.LayoutParams(-1,dp(65)))
        weightChange = label("", 12f, grey)
        weightCard.addView(weightChange)
        weightCard.setOnClickListener { askNumber("Weight in kg",20.0,300.0) { saveWeight(it) } }
        val bmiCard = card(bodyPair, "BMI", Color.rgb(191,90,242))
        bmi = label("--", 24f, ink, true)
        bmiCard.addView(bmi)
        bmiGauge = BmiGauge(this)
        bmiCard.addView(bmiGauge, LinearLayout.LayoutParams(-1,dp(65)))
        bmiCategory = label("",12f,grey)
        bmiCard.addView(bmiCategory)
        height = label("Height: --", 12f, grey)
        bmiCard.addView(height)
        bmiCard.setOnClickListener { askNumber("Height in cm",50.0,250.0) { saveHeight(it) } }
        weightCard.layoutParams = LinearLayout.LayoutParams(0,-1,1f).apply { topMargin=dp(12); marginEnd=dp(5) }
        bmiCard.layoutParams = LinearLayout.LayoutParams(0,-1,1f).apply { topMargin=dp(12); marginStart=dp(5) }
        page.addView(label("Change step goal", 16f, ink, true).apply { setPadding(0,dp(16),0,dp(16)); setOnClickListener { changeGoal() } })

        dashboard = ScrollView(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(page)
        }
        shell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK) }
        content = android.widget.FrameLayout(this)
        shell.addView(content, LinearLayout.LayoutParams(-1,0,1f))
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.rgb(28,28,30))
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        for ((title, action) in listOf<Pair<String, () -> Unit>>("Home" to { onBackPressedHome() }, "Activity" to { openHistory("Steps") }, "Sleep" to { openHistory("Sleep") }, "Profile" to { openProfile() })) {
            val item = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER
                contentDescription = title
                setOnClickListener { action() }
            }
            val icon = label(when(title) { "Home" -> "⌂"; "Activity" -> "↗"; "Sleep" -> "☾"; else -> "●" },22f,grey).apply {
                gravity = android.view.Gravity.CENTER
                includeFontPadding = false
            }
            val caption = label(title,12f,grey,true).apply {
                gravity = android.view.Gravity.CENTER
                includeFontPadding = false
                maxLines = 1
            }
            item.addView(icon, LinearLayout.LayoutParams(-1,dp(30)))
            item.addView(caption, LinearLayout.LayoutParams(-1,dp(20)))
            navItems[title] = icon to caption
            nav.addView(item,LinearLayout.LayoutParams(0,dp(60),1f))
        }
        shell.addView(nav, LinearLayout.LayoutParams(-1,-2))
        setContentView(shell)
        showPage(dashboard)
    }

    private val navItems = mutableMapOf<String, Pair<TextView, TextView>>()
    private fun showPage(view: View) {
        content.removeAllViews()
        (view.parent as? android.view.ViewGroup)?.removeView(view)
        content.addView(view, android.widget.FrameLayout.LayoutParams(-1,-1))
        val selected = when (detail) { "Steps" -> "Activity"; "Sleep" -> "Sleep"; "Profile" -> "Profile"; else -> "Home" }
        for ((name, views) in navItems) {
            val color = if (name == selected) Color.rgb(140,222,72) else grey
            views.first.setTextColor(color)
            views.second.setTextColor(color)
            views.first.background = if (name == selected) GradientDrawable().apply {
                setColor(Color.rgb(48,69,35)); cornerRadius = dp(12).toFloat()
            } else null
            (views.first.parent as? View)?.isSelected = name == selected
        }
    }
    private fun onBackPressedHome() { detail = null; detailPage = null; showPage(dashboard); refreshHealth() }
    private fun updateBmi() {
        val w = kg; val h = meters
        val n = if (w != null && h != null && h > 0) w/(h*h) else null
        bmi.text = n?.let { String.format(Locale.US,"%.1f",it) } ?: "--"
        bmiGauge.update(n)
        bmiCategory.text = when { n == null -> "No data"; n < 18.5 -> "Underweight"; n < 25 -> "Healthy range"; n < 30 -> "Overweight"; else -> "Obesity range" }
    }
    private fun changeGoal() {
        val input = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER; setText(stepGoal.toString()) }
        AlertDialog.Builder(this).setTitle("Daily step goal").setView(input).setPositiveButton("Save") { _, _ ->
            val n = input.text.toString().toIntOrNull()
            if (n != null && n in 100..100000) { goalPrefs.edit().putInt("steps",n).apply(); stepRing.setSubtitle("/ $n"); refreshHealth() }
        }.setNegativeButton("Cancel",null).show()
    }
    private fun openProfile() {
        detail = "Profile"
        val p = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16),dp(20),dp(16),dp(20)) }
        p.addView(label("Profile",32f,ink,true))
        card(p,"Weight",ink).apply { addView(label(weight.text.toString(),18f,ink)); setOnClickListener { askNumber("Weight in kg",20.0,300.0) { saveWeight(it); onBackPressedHome() } } }
        card(p,"Height",ink).apply { addView(label(this@MainActivity.height.text.toString(),18f,ink)); setOnClickListener { askNumber("Height in cm",50.0,250.0) { saveHeight(it); onBackPressedHome() } } }
        card(p,"BMI",ink).addView(label(bmi.text.toString(),22f,ink))
        card(p,"Daily step goal",ink).apply { addView(label(stepGoal.toString(),22f,ink)); setOnClickListener { changeGoal() } }
        val autoPrefs = getSharedPreferences("auto_workout", MODE_PRIVATE)
        card(p,"Automatic workouts",ink).apply {
            addView(android.widget.Switch(this@MainActivity).apply {
                text = "Phone walking / running detection"; isChecked = autoPrefs.getBoolean("enabled", true)
                setOnCheckedChangeListener { _, enabled ->
                    autoPrefs.edit().putBoolean("enabled", enabled).remove("start_7").remove("start_8").apply()
                    registerWorkoutDetection()
                }
            })
            addView(label("Walk 10 min · Run 5 min. Saved on next app refresh after activity ends. Indoor band workouts require sync.",14f,grey))
        }
        showPage(ScrollView(this).apply { addView(p) })
    }

    private fun addReading(bpm: Int) = runOnUiThread {
        if (bpm <= 0) return@runOnUiThread
        recordHeart(bpm)
        WidgetCache.put(this, "heart", bpm.toString())
        readings.add(bpm)
        if (readings.size > 60) readings.removeAt(0)
        value.text = "$bpm bpm"
        heartRing.update(bpm.toString(), 1f)
        status.text = "Live"
        stats.text = "Min ${readings.minOrNull()}   Avg ${readings.average().toInt()}   Max ${readings.maxOrNull()}"
        graph.invalidate()
    }

    private fun recordHeart(bpm: Int) {
        val key = LocalDate.now().toString()
        val old = history.getString(key, null)?.split(",")?.mapNotNull { it.toLongOrNull() }
        val a = if (old?.size == 4) old else listOf(bpm.toLong(), 0L, 0L, bpm.toLong())
        history.edit().putString(key, "${minOf(a[0], bpm.toLong())},${a[1]+bpm},${a[2]+1},${maxOf(a[3], bpm.toLong())}").apply()
    }

    override fun onBackPressed() {
        if (detail != null) {
            detail = null
            detailPage = null
            showPage(dashboard)
            refreshHealth()
        } else super.onBackPressed()
    }

    private fun openHistory(kind: String) {
        detail = kind
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(32))
        }
        detailPage = page
        page.addView(label("‹  Summary", 18f, grey).apply { setOnClickListener { onBackPressed() } })
        page.addView(label(kind, 32f, ink, true))
        val periods = LinearLayout(this)
        for ((name, count) in listOf("Day" to 1, "Week" to 7, "Month" to 30)) {
            periods.addView(label(name, 16f, if (historyDays == count) red else grey, true).apply { gravity = android.view.Gravity.CENTER; setOnClickListener { historyDays = count; openHistory(kind) } }, LinearLayout.LayoutParams(0,dp(48),1f))
        }
        page.addView(periods)
        page.addView(label("Refresh", 16f, ink, true).apply { setOnClickListener { openHistory(kind) } })
        val color = when(kind) { "Heart rate" -> red; "Steps" -> Color.rgb(255,159,10); else -> Color.rgb(125,122,255) }
        if (kind == "Heart rate") page.addView(label("Band readings recorded while connected to this app", 13f, grey))
        if (kind == "Sleep") {
            val target = label("Loading…", 16f, ink)
            page.addView(target)
            if (health() == null) target.text = "Needs Android 14" else read(SleepSessionRecord::class.java, daysAgo(historyDays.toLong()), target) { records ->
                target.text = if (records.isEmpty()) "No sleep data available" else "Sleep sessions by wake-up date"
                for (offset in 0L until historyDays.toLong()) {
                    val date = LocalDate.now().minusDays(offset)
                    val box = card(page, date.format(DateTimeFormatter.ofPattern("EEE, d MMM")), color)
                    val sessions = records.filter { it.endTime.atZone(ZoneId.systemDefault()).toLocalDate() == date }
                    if (sessions.isEmpty()) box.addView(label("No data", 18f, grey))
                    for (session in sessions) {
                        box.addView(label(duration(Duration.between(session.startTime, session.endTime).toMinutes()), 26f, ink, true))
                        val fmt = DateTimeFormatter.ofPattern("d MMM, HH:mm").withZone(ZoneId.systemDefault())
                        box.addView(label("${fmt.format(session.startTime)} – ${fmt.format(session.endTime)}", 14f, grey))
                        addSleepChart(box, session)
                    }
                }
            }
        } else for (offset in 0L until historyDays.toLong()) {
            val date = LocalDate.now().minusDays(offset)
            val box = card(page, date.format(DateTimeFormatter.ofPattern("EEE, d MMM")), color)
            val target = label("Loading…", 22f, ink, true)
            box.addView(target)
            if (kind == "Heart rate") {
                val a = history.getString(date.toString(), null)?.split(",")?.mapNotNull { it.toLongOrNull() }
                target.text = if (a?.size == 4 && a[2] > 0) "Min ${a[0]}   Avg ${a[1]/a[2]}   Max ${a[3]} bpm" else "No recorded data"
            } else {
                val start = date.atStartOfDay(ZoneId.systemDefault()).toInstant()
                val end = minOf(date.plusDays(1).atStartOfDay(ZoneId.systemDefault()).toInstant(), Instant.now())
                val ring = RingView(this, Color.rgb(140,222,72), "--", "/ $stepGoal", true)
                box.addView(ring, LinearLayout.LayoutParams(-1, dp(130)))
                val dist = label("", 14f, grey)
                box.addView(dist)
                dailyTotal(StepsRecord.STEPS_COUNT_TOTAL, start, end, target) { target.text = it?.let { n -> "$n steps" } ?: "No data"; ring.update(it?.toString() ?: "--", (it ?: 0L).toFloat()/stepGoal.toFloat()) }
                dailyTotal(DistanceRecord.DISTANCE_TOTAL, start, end, dist) { dist.text = it?.let { n -> String.format(Locale.US, "%.2f km", n.inMeters / 1000) } ?: "Distance unavailable" }
            }
        }
        showPage(ScrollView(this).apply { setBackgroundColor(Color.BLACK); addView(page) })
    }

    private fun addSleepChart(box: LinearLayout, session: SleepSessionRecord) {
        val stages = session.stages.sortedBy { it.startTime }
        if (stages.isEmpty()) {
            box.addView(label("Sleep stages not supplied by your device", 14f, grey))
            return
        }
        val start = session.startTime
        val end = session.endTime
        val span = Duration.between(start, end).toMillis().coerceAtLeast(1L)
        val segments = stages.mapNotNull {
            val a = Duration.between(start, maxOf(start, it.startTime)).toMillis()
            val b = Duration.between(start, minOf(end, it.endTime)).toMillis()
            if (b <= a) null else SleepSegment(a.toFloat()/span, b.toFloat()/span, it.getType())
        }
        box.addView(SleepChart(this, segments), LinearLayout.LayoutParams(-1, dp(150)))
        val fmt = DateTimeFormatter.ofPattern("HH:mm").withZone(ZoneId.systemDefault())
        box.addView(label("${fmt.format(start)} – ${fmt.format(end)}", 13f, grey))
        val groups = listOf("Awake" to setOf(1,3,7), "REM" to setOf(6), "Light" to setOf(4), "Deep" to setOf(5), "Other / unspecified" to setOf(0,2))
        for ((name, types) in groups) {
            val fraction = segments.filter { it.type in types }.sumOf { (it.end-it.start).toDouble() }
            val row = label("$name   ${if (fraction > 0) duration((fraction*span/60000).toLong()) else "Not recorded"}", 15f, sleepColor(types.first()))
            box.addView(row)
            val bar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal)
            bar.max = 1000
            bar.progress = (fraction*1000).toInt().coerceIn(0,1000)
            bar.progressTintList = android.content.res.ColorStateList.valueOf(sleepColor(types.first()))
            box.addView(bar, LinearLayout.LayoutParams(-1, dp(10)))
        }
        box.addView(label("Stage bars show proportion of session time. Gaps are unrecorded.", 12f, grey))
    }

    private fun <T : Any> dailyTotal(type: AggregationType<T>, start: Instant, end: Instant, target: TextView, done: (T?) -> Unit) {
        val manager = health()
        if (manager == null) { target.text = "Needs Android 14"; return }
        if (!end.isAfter(start)) { done(null); return }
        val filter = TimeInstantRangeFilter.Builder().setStartTime(start).setEndTime(end).build()
        val request = AggregateRecordsRequest.Builder<T>(filter).addAggregationType(type).build()
        try {
            manager.aggregate(request, mainExecutor, object : OutcomeReceiver<AggregateRecordsResponse<T>, HealthConnectException> {
                override fun onResult(result: AggregateRecordsResponse<T>) = done(result.get(type))
                override fun onError(error: HealthConnectException) { target.text = "No access" }
            })
        } catch (e: SecurityException) { target.text = "No access" }
    }

    private fun health(): HealthConnectManager? =
        if (Build.VERSION.SDK_INT >= 34) getSystemService(HealthConnectManager::class.java) else null

    private fun since(from: Instant) = TimeInstantRangeFilter.Builder()
        .setStartTime(from)
        .setEndTime(Instant.now())
        .build()

    private fun daysAgo(days: Long): Instant =
        LocalDate.now().minusDays(days).atStartOfDay(ZoneId.systemDefault()).toInstant()

    private fun day(time: Instant): String =
        DateTimeFormatter.ofPattern("d MMM").withZone(ZoneId.systemDefault()).format(time)

    private fun duration(minutes: Long) = "${minutes / 60}h ${minutes % 60}m"

    // Totals are de-duplicated by Health Connect across phone and band
    private fun <T : Any> total(
        type: AggregationType<T>, target: TextView, done: (T?) -> Unit
    ) {
        val manager = health() ?: return
        val request = AggregateRecordsRequest.Builder<T>(since(daysAgo(0)))
            .addAggregationType(type)
            .build()
        manager.aggregate(request, mainExecutor,
            object : OutcomeReceiver<AggregateRecordsResponse<T>, HealthConnectException> {
                override fun onResult(result: AggregateRecordsResponse<T>) = done(result.get(type))
                override fun onError(error: HealthConnectException) {
                    target.text = "No access"
                }
            })
    }

    private fun <T : Record> read(
        type: Class<T>, from: Instant, target: TextView, done: (List<T>) -> Unit
    ) {
        val manager = health() ?: return
        val request = ReadRecordsRequestUsingFilters.Builder(type)
            .setTimeRangeFilter(since(from))
            .setAscending(false)
            .setPageSize(100)
            .build()
        manager.readRecords(request, mainExecutor,
            object : OutcomeReceiver<ReadRecordsResponse<T>, HealthConnectException> {
                override fun onResult(result: ReadRecordsResponse<T>) = done(result.records)
                override fun onError(error: HealthConnectException) {
                    target.text = "No access"
                }
            })
    }

    private fun refreshHealth() {
        if (health() == null) {
            steps.text = "Needs Android 14"
            return
        }
        total(StepsRecord.STEPS_COUNT_TOTAL, steps) {
            WidgetCache.put(this, "steps", it?.toString() ?: "--")
            todaySteps = it
            steps.text = it?.toString() ?: "--"
            stepRing.update(it?.toString() ?: "--", (it ?: 0L).toFloat() / stepGoal.toFloat())
        }
        total(DistanceRecord.DISTANCE_TOTAL, distance) {
            distance.text = String.format(Locale.US, "%.2f km", (it?.inMeters ?: 0.0) / 1000)
        }
        read(ExerciseSessionRecord::class.java, daysAgo(6), workouts) { showWorkouts(it); importDetectedWorkout(it) }
        read(SleepSessionRecord::class.java, daysAgo(7), sleep) { list ->
            WidgetCache.put(this, "sleep", list.firstOrNull()?.let { duration(Duration.between(it.startTime, it.endTime).toMinutes()) } ?: "No data")
            sleepPreview.removeAllViews()
            list.firstOrNull()?.let { addSleepChart(sleepPreview, it) } ?: run {
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                for ((name,type) in listOf("Awake" to 1,"REM" to 6,"Light" to 4,"Deep" to 5)) {
                    val cell = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(label(name,12f,sleepColor(type),true)); addView(label("--",18f,grey)) }
                    row.addView(cell,LinearLayout.LayoutParams(0,-2,1f))
                }
                sleepPreview.addView(row)
                sleepPreview.addView(label("Sync sleep from your wearable",12f,grey))
            }
            sleep.text = if (list.isEmpty()) "No sleep data" else
                duration(Duration.between(list[0].startTime, list[0].endTime).toMinutes()) +
                    "  (" + day(list[0].endTime) + ")"
        }
        read(WeightRecord::class.java, daysAgo(29), weight) { list ->
            kg = list.firstOrNull()?.weight?.inGrams?.div(1000.0)
            updateBmi()
            weight.text = kg?.let { String.format(Locale.US,"%.1f kg",it) } ?: "No entries"
            val ordered = list.sortedBy { it.time }
            weightTrend.update(ordered.map { it.weight.inGrams / 1000.0 })
            weightChange.text = if (ordered.size >= 2) String.format(Locale.US,"%+.1f kg",(ordered.last().weight.inGrams-ordered.first().weight.inGrams)/1000.0) + " · " + day(ordered.first().time) + "–" + day(ordered.last().time) else "Not enough history"

        }
        read(HeightRecord::class.java, daysAgo(29), height) { list ->
            meters = list.firstOrNull()?.height?.inMeters
            updateBmi()
            height.text = if (list.isEmpty()) "No entries" else
                String.format(Locale.US, "Height: %.0f cm", list[0].height.inMeters * 100)
        }
    }

    private fun workoutName(type: Int) = when (type) {
        ExerciseSessionType.EXERCISE_SESSION_TYPE_WALKING -> "Walk / treadmill walk"
        ExerciseSessionType.EXERCISE_SESSION_TYPE_RUNNING,
        ExerciseSessionType.EXERCISE_SESSION_TYPE_RUNNING_TREADMILL -> "Running"
        ExerciseSessionType.EXERCISE_SESSION_TYPE_BIKING,
        ExerciseSessionType.EXERCISE_SESSION_TYPE_BIKING_STATIONARY -> "Cycling"
        ExerciseSessionType.EXERCISE_SESSION_TYPE_STRENGTH_TRAINING,
        ExerciseSessionType.EXERCISE_SESSION_TYPE_WEIGHTLIFTING -> "Gym"
        else -> "Other workout"
    }

    private fun showWorkouts(list: List<ExerciseSessionRecord>) {
        val names = listOf("Walk / treadmill walk", "Running", "Cycling", "Gym", "Other workout")
        val groups = list.groupBy { workoutName(it.exerciseType) }
        workouts.text = "${list.size} sessions · ${duration(list.sumOf { Duration.between(it.startTime,it.endTime).toMinutes() })}"
        workoutRows.removeAllViews()
        for (name in names) {
            val items = groups[name].orEmpty()
            if (items.isEmpty()) continue
            val minutes = items.sumOf { Duration.between(it.startTime,it.endTime).toMinutes() }
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = android.view.Gravity.CENTER_VERTICAL; setPadding(0,dp(10),0,dp(6)) }
            val symbol = when(name) { "Walk / treadmill walk" -> "🚶"; "Running" -> "🏃"; "Cycling" -> "🚴"; "Gym" -> "◆"; else -> "●" }
            row.addView(label(symbol,22f,ink),LinearLayout.LayoutParams(dp(38),-2))
            val info = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; addView(label(if(name == "Walk / treadmill walk") "Walking" else name,16f,ink,true)); addView(label("${items.size} workouts",12f,grey)) }
            row.addView(info,LinearLayout.LayoutParams(0,-2,1f))
            row.addView(label(duration(minutes),15f,ink,true))
            workoutRows.addView(row)
        }

    }

    private fun askNumber(title: String, min: Double, max: Double, save: (Double) -> Unit) {
        if (health() == null) return
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val number = input.text.toString().toDoubleOrNull()
                if (number != null && number in min..max) save(number)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun saveWeight(kg: Double) = save(
        WeightRecord.Builder(Metadata.Builder().build(), Instant.now(), Mass.fromGrams(kg * 1000))
            .build(), weight)

    private fun saveHeight(cm: Double) = save(
        HeightRecord.Builder(Metadata.Builder().build(), Instant.now(), Length.fromMeters(cm / 100))
            .build(), height)

    private fun save(record: Record, target: TextView) {
        val manager = health() ?: return
        manager.insertRecords(listOf(record), mainExecutor,
            object : OutcomeReceiver<InsertRecordsResponse, HealthConnectException> {
                override fun onResult(result: InsertRecordsResponse) = refreshHealth()
                override fun onError(error: HealthConnectException) {
                    target.text = "Could not save"
                }
            })
    }

    private fun connect() {
        val adapter = getSystemService(BluetoothManager::class.java).adapter
        if (adapter == null || !adapter.isEnabled) {
            show("Turn on Bluetooth and reopen")
            return
        }
        show("Connecting...")
        gatt = adapter.getRemoteDevice(BAND_MAC)
            .connectGatt(this, false, callback, BluetoothDevice.TRANSPORT_LE)
    }

    private fun show(message: String) = runOnUiThread { status.text = message }

    private val bleEvents = java.util.ArrayDeque<String>()
    private var lastHrPacket = ""
    private var hrPacketCount = 0L
    private var hrRepeatCount = 0L
    private var lastHrTime = ""
    private fun timestamp() = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
    private fun rememberBle(message: String) {
        synchronized(bleEvents) {
            if (bleEvents.size >= 300) bleEvents.removeFirst()
            bleEvents.addLast("${timestamp()} $message")
        }
    }
    private fun openBleDiagnostics() {
        val snapshot = synchronized(bleEvents) {
            "HR packets=$hrPacketCount consecutive identical=$hrRepeatCount\nLast HR: $lastHrTime $lastHrPacket\n\n" +
                bleEvents.joinToString("\n")
        }
        val body = TextView(this).apply {
            text = snapshot
            setPadding(dp(16), dp(12), dp(16), dp(12))
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply { addView(body) }
        AlertDialog.Builder(this).setTitle("Bluetooth diagnostics V7.3")
            .setView(scroll).setPositiveButton("Close", null)
            .setNegativeButton("Copy") { _, _ ->
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText("SOOP diagnostics", snapshot))
            }
            .setNeutralButton("Refresh") { _, _ -> openBleDiagnostics() }.show()
    }

    private fun diagnosticBle(event: String, uuid: UUID, data: ByteArray) {
        val hex = data.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
        if (uuid == HR_MEASUREMENT) {
            synchronized(bleEvents) {
                hrPacketCount++
                hrRepeatCount = if (lastHrPacket == hex) hrRepeatCount + 1 else 1
                lastHrPacket = hex
                lastHrTime = timestamp()
            }
            return
        }
        rememberBle("$event uuid=$uuid length=${data.size} data=$hex")
        Log.d("SOOP_BLE_DIAG", "$event uuid=$uuid length=${data.size} data=$hex")
        if (uuid == SoopProtocol.primaryCommand || uuid == SoopProtocol.primaryData ||
            uuid == SoopProtocol.secondaryNotify) {
            val frame = SoopProtocol.decodeCandidate(data)
            rememberBle(if (frame == null) "PROTOCOL unclassified frame"
                else "PROTOCOL candidate group=${frame.group} command=${frame.command} payloadBytes=${frame.payload.size}")
        }
    }

    // All subscription state is confined to the main handler.
    private val subscriptions = java.util.ArrayDeque<Pair<BluetoothGattCharacteristic, Boolean>>()
    private var pendingDescriptor: BluetoothGattDescriptor? = null
    private var subscriptionGatt: BluetoothGatt? = null
    private var subscriptionTimeout: Runnable? = null

    private fun clearSubscriptions() {
        subscriptionTimeout?.let { batteryHandler.removeCallbacks(it) }
        subscriptionTimeout = null
        pendingDescriptor = null
        subscriptions.clear()
        subscriptionGatt = null
    }

    @Suppress("DEPRECATION")
    private fun subscribeNext(g: BluetoothGatt) {
        if (subscriptionGatt !== g || gatt !== g || pendingDescriptor != null) return
        while (subscriptions.isNotEmpty()) {
            val (c, indicate) = subscriptions.removeFirst()
            val d = c.getDescriptor(CCCD)
            val property = if (indicate) BluetoothGattCharacteristic.PROPERTY_INDICATE else BluetoothGattCharacteristic.PROPERTY_NOTIFY
            if (d == null || c.properties and property == 0) {
                rememberBle("SUBSCRIBE unavailable ${c.uuid}")
                continue
            }
            if (!g.setCharacteristicNotification(c, true)) {
                rememberBle("SUBSCRIBE local failure ${c.uuid}")
                continue
            }
            val bytes = if (indicate) BluetoothGattDescriptor.ENABLE_INDICATION_VALUE else BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            pendingDescriptor = d
            val started = if (Build.VERSION.SDK_INT >= 33)
                g.writeDescriptor(d, bytes) == BluetoothStatusCodes.SUCCESS
            else { d.value = bytes; g.writeDescriptor(d) }
            if (!started) {
                pendingDescriptor = null
                g.setCharacteristicNotification(c, false)
                rememberBle("SUBSCRIBE write rejected ${c.uuid}")
                continue
            }
            rememberBle("SUBSCRIBE queued ${c.uuid} indicate=$indicate")
            val timeout = Runnable {
                if (subscriptionGatt === g && pendingDescriptor === d) {
                    rememberBle("SUBSCRIBE timeout ${c.uuid}; disconnecting to avoid overlapping GATT operations")
                    clearSubscriptions()
                    g.disconnect()
                }
            }
            subscriptionTimeout = timeout
            batteryHandler.postDelayed(timeout, 10000L)
            return
        }
        clearSubscriptions()
        readyGatt = g
        startBatteryPolling(g)
    }

    // Only standard/readable characteristics are requested until vendor commands are verified.
    private val readQueue = java.util.ArrayDeque<BluetoothGattCharacteristic>()
    private var activeRead: BluetoothGattCharacteristic? = null
    private var readTimeout: Runnable? = null
    private var readyGatt: BluetoothGatt? = null
    private var readStarted = 0L

    private fun clearReads() {
        readTimeout?.let { batteryHandler.removeCallbacks(it) }
        readTimeout = null
        activeRead = null
        readQueue.clear()
        readyGatt = null
    }

    private fun manualSync() {
        refreshHealth()
        val g = gatt
        if (g == null || readyGatt !== g || subscriptionGatt != null) {
            rememberBle("SYNC unavailable: connection not ready")
            openBleDiagnostics()
            return
        }
        if (activeRead != null || readQueue.isNotEmpty()) {
            rememberBle("SYNC busy; wait for current read")
            openBleDiagnostics()
            return
        }
        rememberBle("SYNC read-only; proprietary writes disabled pending verification")
        val allowed = setOf(BAND_BATTERY_LEVEL_UUID,
            UUID.fromString("00002a00-0000-1000-8000-00805f9b34fb"),
            UUID.fromString("00002a38-0000-1000-8000-00805f9b34fb"),
            UUID.fromString("0000fec9-0000-1000-8000-00805f9b34fb"),
            UUID.fromString("0000fea1-0000-1000-8000-00805f9b34fb"),
            UUID.fromString("0000fea2-0000-1000-8000-00805f9b34fb"))
        g.services.flatMap { it.characteristics }.filter {
            it.uuid in allowed && it.properties and BluetoothGattCharacteristic.PROPERTY_READ != 0
        }.forEach { readQueue.addLast(it) }
        if (readQueue.isEmpty()) rememberBle("SYNC no readable targets")
        pumpReads(g)
        openBleDiagnostics()
    }

    private fun pumpReads(g: BluetoothGatt) {
        if (readyGatt !== g || gatt !== g || activeRead != null || subscriptionGatt != null) return
        while (readQueue.isNotEmpty()) {
            val c = readQueue.removeFirst()
            activeRead = c
            readStarted = android.os.SystemClock.elapsedRealtime()
            rememberBle("TX READ uuid=${c.uuid}")
            if (!g.readCharacteristic(c)) {
                rememberBle("TX rejected uuid=${c.uuid}")
                activeRead = null
                continue
            }
            val timeout = Runnable {
                if (readyGatt === g && activeRead === c) {
                    rememberBle("RX timeout uuid=${c.uuid}; disconnecting")
                    clearReads()
                    g.disconnect()
                }
            }
            readTimeout = timeout
            batteryHandler.postDelayed(timeout, 10000L)
            return
        }
        rememberBle("READ queue complete")
    }

    private fun finishRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, bytes: ByteArray, result: Int) {
        batteryHandler.post {
            if (readyGatt !== g || activeRead !== c) return@post
            readTimeout?.let { batteryHandler.removeCallbacks(it) }
            readTimeout = null
            activeRead = null
            rememberBle("RX READ uuid=${c.uuid} status=$result elapsedMs=${android.os.SystemClock.elapsedRealtime() - readStarted}")
            if (result == BluetoothGatt.GATT_SUCCESS) {
                diagnosticBle("RX", c.uuid, bytes)
                if (c.uuid == BAND_BATTERY_LEVEL_UUID) acceptBattery(bytes)
            }
            pumpReads(g)
        }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            rememberBle("CONNECTION state=$newState status=$status")
            Log.d("SOOP_BLE_DIAG", "CONNECTION state=$newState status=$status")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                show("Connected")
                g.discoverServices()
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                show("Disconnected ($status). Tap here to reconnect")
                batteryHandler.post {
                    if (gatt === g) {
                        clearSubscriptions()
                        clearReads()
                        batteryHandler.removeCallbacks(batteryPoll)
                        battery.text = "Disconnected"
                        gatt = null
                    }
                    g.close()
                }
            }
        }

        @Suppress("DEPRECATION")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            Log.d("SOOP_BLE_DIAG", "SERVICES status=$status")
            g.services.forEach { service ->
                Log.d("SOOP_BLE_DIAG", "SERVICE uuid=${service.uuid}")
                service.characteristics.forEach { characteristic ->
                    Log.d("SOOP_BLE_DIAG", "CHAR uuid=${characteristic.uuid} properties=${characteristic.properties}")
                }
            }
            rememberBle("Services: primary=${g.getService(SoopProtocol.primaryService) != null}, secondary=${g.getService(SoopProtocol.secondaryService) != null}")
            Log.d("SOOP_BLE_DIAG", "PROTOCOL primaryPresent=${g.getService(SoopProtocol.primaryService) != null} secondaryPresent=${g.getService(SoopProtocol.secondaryService) != null}")
            batteryHandler.post {
                if (gatt !== g) return@post
                clearSubscriptions()
                clearReads()
                batteryHandler.removeCallbacks(batteryPoll)
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    rememberBle("Service discovery failed status=$status")
                    show("Service discovery failed")
                    return@post
                }
                subscriptionGatt = g
                fun enqueue(service: UUID, characteristic: UUID, indicate: Boolean) {
                    val c = g.getService(service)?.getCharacteristic(characteristic)
                    if (c == null) rememberBle("SUBSCRIBE missing $characteristic")
                    else subscriptions.addLast(c to indicate)
                }
                enqueue(HR_SERVICE, HR_MEASUREMENT, false)
                enqueue(SoopProtocol.secondaryService, SoopProtocol.secondaryNotify, false)
                enqueue(SoopProtocol.primaryService, SoopProtocol.primaryCommand, true)
                enqueue(SoopProtocol.primaryService, SoopProtocol.primaryData, true)
                show("Waiting for heart rate...")
                subscribeNext(g)
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            batteryHandler.post {
                if (subscriptionGatt !== g || pendingDescriptor !== descriptor) return@post
                subscriptionTimeout?.let { batteryHandler.removeCallbacks(it) }
                subscriptionTimeout = null
                pendingDescriptor = null
                rememberBle("SUBSCRIBE result ${descriptor.characteristic.uuid} status=$status")
                if (status != BluetoothGatt.GATT_SUCCESS)
                    g.setCharacteristicNotification(descriptor.characteristic, false)
                subscribeNext(g)
            }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            finishRead(g, characteristic, value.copyOf(), status)
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            finishRead(g, characteristic, characteristic.value?.copyOf() ?: byteArrayOf(), status)
        }

        @Deprecated("Deprecated in API 33")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            handleNotification(c, c.value ?: return)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            handleNotification(c, value)
        }

        private fun handleNotification(c: BluetoothGattCharacteristic, bytes: ByteArray) {
            diagnosticBle("NOTIFY", c.uuid, bytes)
            if (c.uuid != HR_MEASUREMENT) return
            if (bytes.size < 2) return
            var bpm = bytes[1].toInt() and 0xFF
            // Flag bit 0 set means the value is 16-bit
            if (bytes[0].toInt() and 1 == 1 && bytes.size >= 3) {
                bpm = bpm or ((bytes[2].toInt() and 0xFF) shl 8)
            }
            addReading(bpm)
        }
    }

    private fun startBatteryPolling(g: BluetoothGatt) {
        batteryHandler.post {
            if (gatt !== g) return@post
            batteryHandler.removeCallbacks(batteryPoll)
            if (g.getService(BAND_BATTERY_SERVICE_UUID)?.getCharacteristic(BAND_BATTERY_LEVEL_UUID) == null) {
                battery.text = "Battery: --% (unsupported)"
            } else {
                batteryPoll.run()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun readBattery(g: BluetoothGatt) {
        val c = g.getService(BAND_BATTERY_SERVICE_UUID)?.getCharacteristic(BAND_BATTERY_LEVEL_UUID) ?: return
        if (readyGatt !== g || activeRead != null || readQueue.isNotEmpty()) return
        readQueue.addLast(c)
        pumpReads(g)
    }

    private fun acceptBattery(bytes: ByteArray) {
        val percent = bytes.firstOrNull()?.toInt()?.and(255) ?: return
        if (percent !in 0..100) return
        runOnUiThread {
            battery.text = "$percent%"
            WidgetCache.put(this, "battery", percent.toString())
        }
    }

    override fun onDestroy() {
        clearReads()
        clearSubscriptions()
        batteryHandler.removeCallbacks(batteryPoll)
        gatt?.close()
        gatt = null
        super.onDestroy()
    }
}

private class GraphView(context: Context, private val data: List<Int>, lineColor: Int) : View(context) {
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = lineColor
        style = Paint.Style.STROKE
        strokeWidth = 3 * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        if (data.size < 2) return
        val low = data.minOf { it } - 5
        val high = data.maxOf { it } + 5
        val path = Path()
        data.forEachIndexed { i, bpm ->
            val x = 8f + i * (width - 16f) / (data.size - 1)
            val y = height - (bpm - low) * height.toFloat() / (high - low)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, line)
    }
}

private class RingView(context: Context, private val accent: Int, private var number: String, private var subtitle: String, private val goal: Boolean) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    fun update(text: String, progress: Float) { number = text; fraction = progress.coerceIn(0f,1f); invalidate() }
    fun setSubtitle(text: String) { subtitle = text; invalidate() }
    private var fraction = 0f
    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val cx = width/2f; val cy = height/2f
        val r = minOf(cx,cy)-12*d
        if (r <= 0) return
        p.style = Paint.Style.STROKE; p.strokeWidth = 10*d; p.strokeCap = Paint.Cap.ROUND
        p.color = Color.rgb(55,55,60); canvas.drawCircle(cx,cy,r,p)
        p.color = accent
        if (fraction > 0) canvas.drawArc(cx-r,cy-r,cx+r,cy+r,-90f,360f*fraction,false,p)
        p.style = Paint.Style.FILL; p.textAlign = Paint.Align.CENTER; p.typeface = Typeface.DEFAULT_BOLD
        p.color = Color.WHITE; p.textSize = minOf(30*d,r*0.52f); canvas.drawText(number,cx,cy+4*d,p)
        p.typeface = Typeface.DEFAULT; p.textSize = minOf(12*d,r*0.23f); p.color = Color.LTGRAY
        canvas.drawText(subtitle,cx,cy+23*d,p)
        if (goal && number != "--") { p.color = accent; canvas.drawText("${(fraction*100).toInt()}%",cx,cy-20*d,p) }
    }
}
private data class SleepSegment(val start: Float, val end: Float, val type: Int)
private fun sleepColor(type: Int): Int = when(type) {
    1,3,7 -> Color.rgb(245,163,109)
    6 -> Color.rgb(166,182,255)
    4 -> Color.rgb(119,121,238)
    5 -> Color.rgb(86,77,190)
    else -> Color.GRAY
}
private class SleepChart(context: Context, private val segments: List<SleepSegment>) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    override fun onDraw(canvas: Canvas) {
        val d = resources.displayMetrics.density
        val left = 52*d; val w = (width-left-4*d).coerceAtLeast(1f); val h = height/5f
        val names = listOf("Awake", "REM", "Light", "Deep", "Other")
        p.textSize = 11*d
        for (i in names.indices) {
            val y = i*h+h/2
            p.color = Color.LTGRAY; canvas.drawText(names[i],0f,y+4*d,p)
            p.color = Color.rgb(55,55,60); canvas.drawLine(left,y,left+w,y,p)
        }
        for (s in segments) {
            val lane = when(s.type) { 1,3,7 -> 0; 6 -> 1; 4 -> 2; 5 -> 3; else -> 4 }
            p.color = sleepColor(s.type)
            canvas.drawRoundRect(left+s.start*w,lane*h+3*d,left+s.end*w,(lane+1)*h-3*d,3*d,3*d,p)
        }
    }
}

private object WidgetCache {
    fun put(context: Context, key: String, value: String) {
        val prefs = context.getSharedPreferences("widget_cache", Context.MODE_PRIVATE)
        prefs.edit().putString(key, value).putString(key+"_date", LocalDate.now().toString()).putLong(key+"_time", System.currentTimeMillis()).apply()
        // Limit redraws during frequent Bluetooth notifications.
        val now = android.os.SystemClock.elapsedRealtime()
        if (key != "heart" || now - lastHeart >= 15000L) {
            if (key == "heart") lastHeart = now
            val manager = android.appwidget.AppWidgetManager.getInstance(context)
            val provider = when(key) { "heart" -> HeartWidget(); "sleep" -> SleepWidget(); "battery" -> BatteryWidget(); else -> StepsWidget() }
            provider.onUpdate(context, manager, manager.getAppWidgetIds(android.content.ComponentName(context, provider.javaClass)))
            val activity = ActivityWidget()
            activity.onUpdate(context, manager, manager.getAppWidgetIds(android.content.ComponentName(context, ActivityWidget::class.java)))
        }
    }
    private var lastHeart = -15000L
}

abstract class HealthWidget(private val kind: String) : android.appwidget.AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: android.appwidget.AppWidgetManager, ids: IntArray) {
        val prefs = context.getSharedPreferences("widget_cache", Context.MODE_PRIVATE)
        val key = when(kind) { "Heart rate" -> "heart"; "Sleep" -> "sleep"; "Band battery" -> "battery"; else -> "steps" }
        val raw = if (key == "steps" && prefs.getString("steps_date", "") != LocalDate.now().toString()) "--" else prefs.getString(key, "--") ?: "--"
        val bitmap = android.graphics.Bitmap.createBitmap(400, 400, android.graphics.Bitmap.Config.ARGB_8888)
        val c = Canvas(bitmap)
        val p = Paint(Paint.ANTI_ALIAS_FLAG)
        p.color = Color.rgb(30,30,34); c.drawRoundRect(0f,0f,400f,400f,48f,48f,p)
        fun text(s: String, y: Float, size: Float, color: Int) {
            p.style = Paint.Style.FILL; p.color = color; p.textSize = size; p.textAlign = Paint.Align.CENTER; p.typeface = Typeface.create("sans-serif", Typeface.BOLD); c.drawText(s,200f,y,p)
        }
        val widgetGoal = context.getSharedPreferences("goals", Context.MODE_PRIVATE).getInt("steps",8000)
        val green = Color.rgb(165,245,50); val pink = Color.rgb(255,82,120); val purple = Color.rgb(166,155,255)
        val accent = when(key) { "heart" -> pink; "sleep" -> purple; else -> green }
        text(if(kind == "Activity") "Daily activity" else kind, 52f, 28f, accent)
        if (key == "steps") {
            p.style = Paint.Style.STROKE; p.strokeWidth = 18f; p.strokeCap = Paint.Cap.ROUND; p.color = Color.rgb(58,65,48)
            c.drawCircle(200f,190f,105f,p); p.color = green
            c.drawArc(95f,85f,305f,295f,-90f,360f*((raw.toFloatOrNull() ?: 0f)/widgetGoal.toFloat()).coerceIn(0f,1f),false,p)
            text(raw,205f,48f,Color.WHITE); text("/ $widgetGoal",240f,24f,Color.LTGRAY)
            text(if(kind == "Activity") "Steps goal" else "Steps today",338f,24f,Color.LTGRAY)
        } else {
            text(if(key == "battery" && raw != "--") "$raw%" else raw,200f,if(key == "sleep") 43f else 76f,Color.WHITE)
            text(when(key) { "heart" -> "bpm · last reading"; "battery" -> "Last battery reading"; else -> "Last sleep session" },250f,24f,Color.LTGRAY)
        }
        val time = prefs.getLong(key+"_time",0L)
        text(if(time == 0L || raw == "--") "Open app to sync" else "Synced " + SimpleDateFormat("dd MMM HH:mm", Locale.getDefault()).format(Date(time)),378f,19f,Color.LTGRAY)
        for(id in ids) {
            val views = android.widget.RemoteViews(context.packageName,R.layout.health_widget)
            views.setImageViewBitmap(R.id.widget_image,bitmap)
            val intent = android.content.Intent(context,MainActivity::class.java).apply { if(kind != "Activity" && kind != "Band battery") putExtra("widget_detail",kind) }
            views.setOnClickPendingIntent(R.id.widget_image,android.app.PendingIntent.getActivity(context,id,intent,android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE))
            manager.updateAppWidget(id,views)
        }
    }
}
class StepsWidget : HealthWidget("Steps")
class HeartWidget : HealthWidget("Heart rate")
class SleepWidget : HealthWidget("Sleep")
class ActivityWidget : HealthWidget("Activity")

class BatteryWidget : HealthWidget("Band battery")

private class WeightTrend(context: Context) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private var values = emptyList<Double>()
    fun update(v: List<Double>) { values = v; invalidate() }
    override fun onDraw(canvas: Canvas) {
        if (values.size < 2) return
        val lo = values.minOrNull()!!; val hi = values.maxOrNull()!!
        val pad = 8f * resources.displayMetrics.density
        val path = Path()
        values.forEachIndexed { i,v ->
            val x = pad + (width-2*pad)*i/(values.size-1)
            val y = if(hi==lo) height/2f else height-pad-((v-lo)/(hi-lo)).toFloat()*(height-2*pad)
            if(i==0) path.moveTo(x,y) else path.lineTo(x,y)
        }
        p.color=Color.rgb(100,210,255); p.style=Paint.Style.STROKE; p.strokeWidth=3f*resources.displayMetrics.density
        canvas.drawPath(path,p)
    }
}
private class BmiGauge(context: Context) : View(context) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private var value: Double? = null
    fun update(v: Double?) { value=v; invalidate() }
    override fun onDraw(canvas: Canvas) {
        val d=resources.displayMetrics.density; val cx=width/2f; val cy=height-8*d
        val r=minOf(cx-8*d,cy-6*d); if(r<=0) return
        val bounds=doubleArrayOf(10.0,18.5,25.0,30.0,40.0)
        val colors=intArrayOf(0xff5fa5ef.toInt(),0xff76d66a.toInt(),0xffe6bd50.toInt(),0xffe96a65.toInt())
        p.style=Paint.Style.STROKE; p.strokeWidth=7*d
        for(i in colors.indices) { p.color=colors[i]; canvas.drawArc(cx-r,cy-r,cx+r,cy+r,180f+((bounds[i]-10)/30*180).toFloat(),((bounds[i+1]-bounds[i])/30*180).toFloat(),false,p) }
        value?.let { val a=Math.PI+((it.coerceIn(10.0,40.0)-10)/30)*Math.PI; p.color=Color.WHITE; p.strokeWidth=2*d; canvas.drawLine(cx,cy,cx+(r-6*d)*kotlin.math.cos(a).toFloat(),cy+(r-6*d)*kotlin.math.sin(a).toFloat(),p) }
    }
}


class WorkoutReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: android.content.Intent) {
        val result = com.google.android.gms.location.ActivityTransitionResult.extractResult(intent) ?: return
        val prefs = context.getSharedPreferences("auto_workout", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("enabled", true)) return
        for (event in result.transitionEvents) {
            val type = event.activityType
            if (type != 7 && type != 8) continue
            val elapsed = event.elapsedRealTimeNanos / 1000000L
            val time = System.currentTimeMillis() - (android.os.SystemClock.elapsedRealtime() - elapsed)
            val key = "start_$type"
            if (event.transitionType == 0) {
                if (!prefs.contains(key)) prefs.edit().putLong(key, time).apply()
            } else if (event.transitionType == 1) {
                val start = prefs.getLong(key, 0L)
                val edit = prefs.edit().remove(key)
                val length = time - start
                if (start > 0 && length >= (if (type == 7) 600000L else 300000L) && length <= 86400000L) {
                    edit.putString("pending_${type}_$start", "$type,$start,$time")
                }
                edit.apply()
            }
        }
    }
}
