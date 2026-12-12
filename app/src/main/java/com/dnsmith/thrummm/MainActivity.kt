// SPDX-License-Identifier: GPL-3.0-or-later
package com.dnsmith.thrummm

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.app.TimePickerDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.text.TextUtils
import android.annotation.SuppressLint
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import app.stillbell.tasks.Provider
import app.stillbell.tasks.ProviderException
import app.stillbell.tasks.Task
import app.stillbell.tasks.Assistant
import app.stillbell.tasks.TaskActions
import app.stillbell.tasks.TaskCalendar
import app.stillbell.tasks.TaskStatus
import app.stillbell.tasks.TasksModule
import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import org.json.JSONObject
import org.json.JSONArray

class MainActivity : Activity() {
    private enum class Page(val title: String, val icon: String) {
        RULES("Rules", "rules"), TASKS("Tasks", "check"), HISTORY("History", "history"), SETTINGS("Settings", "settings")
    }

    private val ui by lazy { StillUi(this) }
    private val settings by lazy { RuleSettings(this) }
    private val log by lazy { NotificationLog.get(this) }
    private val manager by lazy { getSystemService(NotificationManager::class.java) }
    private val component by lazy { ComponentName(this, VibeListenerService::class.java) }
    private val appNames = HashMap<String, String>()
    private val appIcons = android.util.LruCache<String, Drawable.ConstantState>(80)
    private var page = Page.RULES
    private var draft: Rule? = null
    private var initialDraft: Rule? = null
    private var chainDraft: List<VibrationBlock>? = null
    private var picking = false
    private var installed: List<String> = emptyList()
    private var appQuery = ""
    private var ruleFilter = 0
    private var historyQuery = ""
    private var onlyHandled = false
    private var historyLimit = 60
    private var historyPanel: LinearLayout? = null
    private var entries = emptyList<LogEntry>()
    private var visible = false
    // Tasks setup form. The key is deliberately not saved in instance state.
    private var tasksProvider: Provider? = null
    private var tasksModel = ""
    private var tasksKey = ""
    private lateinit var root: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var content: LinearLayout
    private val clock by lazy { android.text.format.DateFormat.getTimeFormat(this) }
    private val date by lazy { DateFormat.getDateInstance(DateFormat.MEDIUM) }
    private val refreshHistory = object : Runnable {
        override fun run() {
            val latest = log.entries()
            if (latest != entries) {
                entries = latest
                historyPanel?.let(::fillHistory)
            }
            if (visible && page == Page.HISTORY && draft == null) root.postDelayed(this, 2500)
        }
    }

    private var tasksSignature = ""
    // The undo bar shown for a few seconds after a task is completed or dismissed.
    private var undoLabel = ""
    private var undoAction: (() -> Unit)? = null
    private var undoUntil = 0L
    private val clearUndo = Runnable {
        undoAction = null
        if (page == Page.TASKS && draft == null) show(scroll.scrollY)
    }
    private val refreshTasks = object : Runnable {
        override fun run() {
            if (signatureOfTasks() != tasksSignature) show(scroll.scrollY)
            else if (visible && page == Page.TASKS && draft == null) root.postDelayed(this, 3000)
        }
    }

    private fun signatureOfTasks(): String {
        val status = TasksModule.status(this)
        val tasks = TasksModule.tasks(this).joinToString { "${it.id}${it.status}${it.snoozedUntil}" }
        return "${TasksModule.pendingCount(this)}|${status.lastRun}|$tasks"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        page = savedInstanceState?.getString("page")?.let(Page::valueOf) ?: Page.RULES
        draft = savedInstanceState?.getString("draft")?.let { Rule.fromJson(JSONObject(it)) }
        chainDraft = savedInstanceState?.getString("chain_draft")?.let { JSONArray(it).decodeBlocks() }
        initialDraft = savedInstanceState?.getString("initial_draft")?.let { Rule.fromJson(JSONObject(it)) }
        picking = savedInstanceState?.getBoolean("picking") == true
        appQuery = savedInstanceState?.getString("app_query").orEmpty()
        ruleFilter = savedInstanceState?.getInt("rule_filter") ?: 0
        historyQuery = savedInstanceState?.getString("history_query").orEmpty()
        onlyHandled = savedInstanceState?.getBoolean("history_handled") == true
        if (savedInstanceState == null && intent?.getBooleanExtra(TaskActions.EXTRA_OPEN, false) == true) page = Page.TASKS
        loadApps()
        show(savedInstanceState?.getInt("scroll") ?: 0)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(TaskActions.EXTRA_OPEN, false) && draft == null && chainDraft == null && !picking) {
            page = Page.TASKS
            show()
        }
    }

    override fun onResume() {
        super.onResume()
        visible = true
        if (draft == null) show(scroll.scrollY)
    }

    override fun onPause() {
        visible = false
        root.removeCallbacks(refreshHistory)
        root.removeCallbacks(refreshTasks)
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("page", page.name)
        outState.putString("draft", draft?.toJson()?.toString())
        outState.putString("initial_draft", initialDraft?.toJson()?.toString())
        outState.putString("chain_draft", chainDraft?.encodeBlocks()?.toString())
        outState.putBoolean("picking", picking)
        outState.putString("app_query", appQuery)
        outState.putInt("rule_filter", ruleFilter)
        outState.putString("history_query", historyQuery)
        outState.putBoolean("history_handled", onlyHandled)
        outState.putInt("scroll", scroll.scrollY)
        super.onSaveInstanceState(outState)
    }

    @Deprecated("Activity back handling")
    override fun onBackPressed() {
        when {
            chainDraft != null -> closeChain()
            picking -> closePicker()
            draft != null -> closeEditor()
            page != Page.RULES -> { page = Page.RULES; show() }
            else -> super.onBackPressed()
        }
    }

    private fun loadApps() {
        Thread {
            val pm = packageManager
            val launcherApps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .mapTo(HashSet()) { it.activityInfo.packageName }
            val byLabel = compareBy<Pair<String, String>, String>(String.CASE_INSENSITIVE_ORDER) { it.second }
            val packages = pm.getInstalledApplications(0)
                .filter { it.enabled && it.packageName != packageName }
                .map { it.packageName to pm.getApplicationLabel(it).toString() }
                .sortedWith(compareBy<Pair<String, String>> { it.first !in launcherApps }.then(byLabel))
            runOnUiThread {
                installed = packages.map { it.first }
                packages.forEach { (pkg, title) -> appNames[pkg] = title }
                if (picking && !isFinishing && !isDestroyed) show(scroll.scrollY)
            }
        }.start()
    }

    private fun show(position: Int = 0): Unit = with(ui) {
        if (::root.isInitialized) {
            root.removeCallbacks(refreshHistory)
            root.removeCallbacks(refreshTasks)
            root.removeCallbacks(clearUndo)
        }
        historyPanel = null
        root = column().apply {
            setBackgroundColor(Tone.background)
            isFocusableInTouchMode = true
        }
        window.setDecorFitsSystemWindows(false)
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        root.setOnApplyWindowInsetsListener { view, insets ->
            val safe = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            view.setPadding(safe.left, safe.top, safe.right, maxOf(safe.bottom, ime.bottom))
            insets
        }
        setContentView(root)

        val editing = draft
        when {
            chainDraft != null -> toolbar("Build a vibration", "back", "Back", ::closeChain)
            picking -> toolbar("Choose apps", "back", "Back", ::closePicker)
            editing != null -> toolbar(
                if (settings.rules.any { it.id == editing.id }) "Edit rule" else "New rule",
                "close", "Close", ::closeEditor,
                if (settings.rules.any { it.id == editing.id }) ::ruleMenu else null,
            )
            else -> brandBar()
        }

        scroll = ScrollView(this@MainActivity).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            clipToPadding = false
        }
        content = column().apply { setPadding(dp(22), dp(9), dp(22), dp(22)) }
        scroll.addView(content, FrameLayout.LayoutParams(-1, -2))
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        when {
            chainDraft != null -> showChain()
            picking -> showApps()
            editing != null -> showEditor(editing)
            else -> {
                when (page) {
                    Page.RULES -> showRules()
                    Page.TASKS -> showTasks()
                    Page.HISTORY -> showHistory()
                    Page.SETTINGS -> showSettings()
                }
                if (page == Page.TASKS) undoBar()
                nav()
            }
        }
        if (position > 0) scroll.post { scroll.scrollTo(0, position) }
    }

    private fun toolbar(title: String, glyph: String, label: String, back: () -> Unit, menu: ((View) -> Unit)? = null) = with(ui) {
        val bar = row().apply {
            setPadding(dp(12), dp(2), dp(12), dp(3))
            addView(iconButton(glyph, label, back))
            gap(7)
            weight(text(title, 21, bold = true).apply { isAccessibilityHeading = true })
        }
        if (menu != null) {
            val button = iconButton("more", "Rule options") {}
            button.setOnClickListener { menu(it) }
            bar.addView(button)
        }
        root.addView(bar, LinearLayout.LayoutParams(-1, -2))
    }

    private fun brandBar() = with(ui) {
        val bar = row().apply {
            setPadding(dp(22), dp(8), dp(22), dp(9))
            addView(tile("bell", Tone.lavender, Tone.violet, 34))
            gap(9)
            weight(text("Stillbell", 20, bold = true).apply { letterSpacing = -.025f })
            val active = manager.isNotificationListenerAccessGranted(component) && !settings.paused
            val label = when {
                settings.paused -> "Paused"
                active -> "Active"
                else -> "Setup needed"
            }
            val color = if (active) Tone.green else Tone.violet
            addView(row().apply {
                minimumHeight = dp(48)
                val badge = row().apply {
                    background = shape(if (active) Tone.mint else Tone.lavender, 50)
                    padding(this, 12, 7)
                    addView(View(context).apply { background = shape(color, 8) }, LinearLayout.LayoutParams(dp(6), dp(6)))
                    gap(6)
                    addView(text(label, 12, color, true))
                }
                addView(badge)
                ripple(this, 20) { if (active || settings.paused) switchPage(Page.SETTINGS) else openAccess() }
                contentDescription = "Notification rules, $label"
            })
        }
        root.addView(bar, LinearLayout.LayoutParams(-1, -2))
    }

    private fun nav() = with(ui) {
        root.addView(divider())
        root.addView(row().apply {
            setBackgroundColor(Tone.background)
            padding(this, 17, 6)
            Page.entries.forEach { destination ->
                val selected = page == destination
                val color = if (selected) Tone.violet else Tone.secondary
                val item = column().apply {
                    gravity = Gravity.CENTER
                    minimumHeight = dp(56)
                    addView(row().apply {
                        gravity = Gravity.CENTER
                        if (selected) background = shape(Tone.lavender, 13)
                        addView(glyph(destination.icon, color), LinearLayout.LayoutParams(dp(21), dp(21)))
                    }, LinearLayout.LayoutParams(dp(58), dp(29)))
                    gap(4)
                    addView(text(destination.title, 11, color, selected), LinearLayout.LayoutParams(-2, -2))
                    contentDescription = destination.title
                    isSelected = selected
                    ripple(this, 14) { if (!selected) switchPage(destination) }
                }
                weight(item)
            }
        }, LinearLayout.LayoutParams(-1, -2))
    }

    private fun switchPage(destination: Page) {
        hideKeyboard()
        page = destination
        show()
    }

    private fun heading(value: String) = ui.text(value, 30, bold = true).apply {
        letterSpacing = -.045f
        isAccessibilityHeading = true
    }

    private fun section(value: String) = ui.text(value, 16, bold = true).apply {
        isAccessibilityHeading = true
    }

    private fun showRules(): Unit = with(ui) {
        val rules = settings.rules
        val active = rules.count { it.enabled }
        content.addView(FrameLayout(this@MainActivity).apply {
            background = shape(Tone.lavender, 26)
            clipToOutline = true
            addView(BellArtwork(context).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, FrameLayout.LayoutParams(dp(136), dp(136), Gravity.END or Gravity.CENTER_VERTICAL))
            addView(column().apply {
                setPadding(dp(20), dp(20), dp(119), dp(20))
                addView(heading("Rules"))
                gap(5)
                addView(text(if (rules.isEmpty()) "No rules yet" else "$active active of ${rules.size} rules", 13, Tone.secondary))
                gap(16)
                addView(button("New rule", "plus", true) { openEditor(Rule()) })
            }, FrameLayout.LayoutParams(-1, -2))
        })
        content.gap(18)
        if (!manager.isNotificationListenerAccessGranted(component)) {
            content.addView(option("Enable notification access", "Required to run rules", "bell", Tone.peach, Tone.brown, ::openAccess))
            content.gap(19)
        }

        content.addView(option("Set up vibration", "Choose a pattern for your apps", "vibrate", Tone.lavender, Tone.violet) {
            openEditor(Rule(effect = Effect.VIBRATE))
        })
        content.gap(18)

        if (rules.isEmpty()) {
            content.addView(section("Start with a rule"))
            content.gap(10)
            listOf(
                Triple(Effect.COOLDOWN, "Quiet repeat alerts", "Let the first one through"),
                Triple(Effect.DISMISS, "Dismiss distractions", "Clear alerts from chosen apps"),
                Triple(Effect.BATCH, "Batch notifications", "Bring them back together"),
            ).forEach { (action, title, detail) ->
                val (background, color) = action.colors()
                content.addView(option(title, detail, action.icon, background, color) {
                    openEditor(Rule(effect = action))
                })
                content.gap(8)
            }
            return@with
        }

        content.addView(row().apply {
            weight(section("Your rules"))
            addView(text("First match wins", 12, Tone.secondary))
        })
        content.gap(7)
        content.addView(row().apply {
            listOf("All", "Active", "Paused").forEachIndexed { index, label ->
                addView(chip(label, index == ruleFilter) { ruleFilter = index; show() })
                gap(7)
            }
        })
        content.gap(9)

        val filtered = when (ruleFilter) {
            1 -> rules.filter { it.enabled }
            2 -> rules.filterNot { it.enabled }
            else -> rules
        }
        if (filtered.isEmpty()) content.addView(emptyCard("No ${if (ruleFilter == 1) "active" else "paused"} rules", "rules"))
        filtered.forEach { rule ->
            content.addView(ruleCard(rule))
            content.gap(8)
        }
    }

    private fun ruleCard(rule: Rule) = with(ui) {
        val (fill, ink) = rule.effect.colors()
        panel().apply {
            val card = row().apply {
                padding(this, 13, 12)
                val body = row().apply {
                    addView(tile(rule.effect.icon, fill, ink))
                    gap(12)
                    weight(column().apply {
                        addView(text(rule.actionLabel, 15, bold = true))
                        gap(4)
                        addView(text(ruleApps(rule), 13, Tone.secondary).apply {
                            maxLines = 2
                            ellipsize = TextUtils.TruncateAt.END
                        })
                        if (rule.effect == Effect.VIBRATE) {
                            gap(4)
                            val strength = rule.strength.takeIf { it != VibrationStrength.SYSTEM }?.label
                            addView(text(listOfNotNull(rule.vibrationLabel(), strength).joinToString(" · "), 12, Tone.secondary))
                        }
                        rule.keyword.takeIf(String::isNotBlank)?.let {
                            gap(4)
                            addView(text("“$it”", 12, Tone.secondary).apply {
                                maxLines = 1
                                ellipsize = TextUtils.TruncateAt.END
                            })
                        }
                        rule.start?.let { start -> rule.end?.let { end ->
                            gap(4)
                            addView(text("${timeLabel(start)} – ${timeLabel(end)}", 12, Tone.secondary))
                        } }
                    })
                    ripple(this, 12) { openEditor(rule) }
                }
                weight(body)
                gap(4)
                addView(toggle(rule.enabled, "Enable ${rule.actionLabel}") { enabled ->
                    settings.rules = settings.rules.map { if (it.id == rule.id) it.copy(enabled = enabled) else it }
                    show(scroll.scrollY)
                })
            }
            addView(card)
        }
    }

    private fun option(
        title: String, detail: String?, icon: String, fill: Int, tint: Int, click: () -> Unit,
    ) = with(ui) {
        panel().apply {
            addView(row().apply {
                padding(this, 13, 11)
                addView(tile(icon, fill, tint))
                gap(12)
                weight(column().apply {
                    addView(text(title, 15, bold = true))
                    if (!detail.isNullOrBlank()) {
                        gap(4)
                        addView(text(detail, 12, Tone.secondary).apply {
                            maxLines = 3
                            ellipsize = TextUtils.TruncateAt.END
                        })
                    }
                })
                gap(9)
                addView(glyph("next", Tone.secondary), LinearLayout.LayoutParams(dp(17), dp(17)))
            })
            ripple(this, 22, click)
        }
    }

    private fun chip(label: String, selected: Boolean, click: () -> Unit) = with(ui) {
        row().apply {
            gravity = Gravity.CENTER
            minimumHeight = dp(44)
            addView(text(label, 12, if (selected) Tone.violet else Tone.secondary, selected).apply {
                padding(this, 12, 8)
                background = shape(if (selected) Tone.lavender else Tone.white, 50, if (selected) null else Tone.line)
            })
            isSelected = selected
            ripple(this, 16, click)
        }
    }

    private fun toggle(on: Boolean, name: String, change: (Boolean) -> Unit) = Switch(this).apply {
        minHeight = ui.dp(48)
        minWidth = ui.dp(48)
        isChecked = on
        contentDescription = name
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
        thumbTintList = ColorStateList(states, intArrayOf(Tone.violet, Tone.white))
        trackTintList = ColorStateList(states, intArrayOf(Tone.rgb("#C8B8EE"), Tone.rgb("#A59DB4")))
        setOnCheckedChangeListener { _, value -> change(value) }
    }

    private fun emptyCard(label: String, icon: String) = with(ui) {
        panel().apply {
            gravity = Gravity.CENTER
            padding(this, 16, 24)
            addView(tile(icon, Tone.lavender, Tone.violet))
            gap(12)
            addView(text(label, 14, Tone.secondary, true))
        }
    }

    private fun openEditor(rule: Rule) {
        draft = rule
        initialDraft = rule
        show()
    }

    private fun closeEditor() {
        val current = draft ?: return
        if (initialDraft == current) {
            finishEditor()
        } else AlertDialog.Builder(this).setTitle("Discard changes?")
            .setNegativeButton("Keep editing", null)
            .setPositiveButton("Discard") { _, _ -> finishEditor() }
            .show()
    }

    private fun finishEditor() {
        hideKeyboard()
        draft = null
        initialDraft = null
        chainDraft = null
        picking = false
        show()
    }

    private fun openAccess() {
        startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).apply {
            putExtra(Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME, this@MainActivity.component.flattenToString())
        }.let { if (it.resolveActivity(packageManager) != null) it else Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS) })
    }

    private fun hideKeyboard() {
        currentFocus?.let {
            getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(it.windowToken, 0)
            it.clearFocus()
        }
    }

    private fun showEditor(rule: Rule): Unit = with(ui) {
        val action = rule.effect
        val (fill, tint) = action.colors()
        content.addView(section("When a notification arrives"))
        content.gap(9)
        content.addView(option("Apps", ruleApps(rule), "apps", Tone.blue, Tone.navy) {
            hideKeyboard()
            picking = true
            appQuery = ""
            show()
        })
        content.gap(8)
        content.addView(panel().apply {
            padding(this, 13, 10)
            addView(row().apply {
                addView(tile("text", Tone.pink, Tone.rose))
                gap(12)
                weight(column().apply {
                    addView(text("Contains text", 15, bold = true))
                    gap(2)
                    addView(input(rule.keyword, "Any text").apply {
                        contentDescription = "Text to match"
                        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
                        filters = arrayOf(android.text.InputFilter.LengthFilter(150))
                        watching { value -> draft = draft?.copy(keyword = value) }
                    })
                })
            })
        })
        content.gap(8)
        val start = rule.start
        val end = rule.end
        val schedule = if (start != null && end != null) "${timeLabel(start)} – ${timeLabel(end)}" else "Any time"
        content.addView(option("Time window", schedule, "clock", Tone.peach, Tone.brown, ::chooseSchedule))
        content.gap(22)

        content.addView(section("Then"))
        content.gap(9)
        content.addView(option(action.label, action.detail, action.icon, fill, tint, ::chooseEffect))
        if (action.defaultMinutes > 0) {
            content.gap(8)
            val durationTitle = if (action == Effect.BATCH) "Batch interval" else "Duration"
            content.addView(option(durationTitle, durationLabel(rule.minutes), "clock", fill, tint) {
                choose(durationTitle, action.durations.map(::durationLabel), action.durations.indexOf(rule.minutes)) {
                    updateDraft { copy(minutes = action.durations[it]) }
                }
            })
        }
        if (action == Effect.COOLDOWN) {
            content.gap(8)
            content.addView(option("Group repeats by", if (rule.conversation) "Conversation" else "App", "stack", fill, tint) {
                choose("Group repeats by", listOf("Conversation", "App"), if (rule.conversation) 0 else 1) {
                    updateDraft { copy(conversation = it == 0) }
                }
            })
        }
        if (action == Effect.VIBRATE) {
            content.gap(8)
            content.addView(option("Pattern", rule.vibrationLabel(), "wave", fill, tint, ::openChain))
            content.gap(8)
            if (Buzzer.supportsStrength(this@MainActivity)) {
                content.addView(option("Strength", rule.strength.label, "vibrate", fill, tint, ::chooseStrength))
                content.gap(8)
            }
            content.addView(button("Test vibration", "vibrate") {
                Buzzer.vibrate(this@MainActivity, rule.vibrationTimings(), rule.strength)
            })
            content.gap(8)
            content.addView(option("Original app alerts", "Android notification settings", "settings", Tone.blue, Tone.navy) {
                openSourceAlertSettings(rule.apps)
            })
        }
        if (action == Effect.TASK) {
            content.gap(8)
            val on = TasksModule.isActive(this@MainActivity)
            content.addView(infoCard(
                if (on) "The original notification stays" else "Tasks is off",
                if (on) "Stillbell queues a copy for your AI provider and leaves the notification in the shade."
                else "Matching notifications are kept as they are until you turn on Tasks in the Tasks tab.",
                "bell", if (on) Tone.mint else Tone.peach, if (on) Tone.green else Tone.brown,
            ))
        }
        if (action == Effect.REMIND && !manager.areNotificationsEnabled()) {
            content.gap(8)
            content.addView(option("Allow reminder notifications", null, "bell", Tone.peach, Tone.brown, ::requestReminderAccess))
        }

        footer(if (settings.rules.any { it.id == rule.id }) "Save changes" else "Save rule", ::trySave)
    }

    private fun footer(label: String, action: () -> Unit): View = with(ui) {
        val button = button(label, primary = true, click = action)
        root.addView(divider())
        root.addView(column().apply {
            setPadding(dp(22), dp(9), dp(22), dp(10))
            addView(button, LinearLayout.LayoutParams(-1, -2))
        })
        button
    }

    private fun trySave() {
        val rule = draft?.let { it.copy(keyword = it.keyword.trim()) } ?: return
        val previous = settings.rules.firstOrNull { it.id == rule.id }
        val acrossApps = rule.apps.isEmpty() && rule.keyword.isBlank()
        if (acrossApps && rule.effect == Effect.DISMISS && rule.enabled && previous != rule) {
            val detail = if (rule.start == null) "This rule will dismiss notifications from every app."
            else "This rule will dismiss notifications from every app in the selected time window."
            AlertDialog.Builder(this).setTitle("Dismiss across all apps?")
                .setMessage(detail)
                .setNegativeButton("Keep editing", null)
                .setPositiveButton("Save rule") { _, _ -> save(rule) }
                .show()
        } else save(rule)
    }

    private fun save(rule: Rule) {
        val all = settings.rules
        settings.rules = if (all.any { it.id == rule.id }) all.map { if (it.id == rule.id) rule else it } else all + rule
        ruleFilter = 0
        if (page != Page.RULES) page = Page.RULES
        finishEditor()
        if (rule.effect == Effect.REMIND && Build.VERSION.SDK_INT >= 33 && !manager.areNotificationsEnabled() &&
            !getPreferences(Context.MODE_PRIVATE).getBoolean("reminder_prompt_shown", false)
        ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    private fun chooseEffect(): Unit = with(ui) {
        hideKeyboard()
        val list = column().apply { padding(this, 17, 8) }
        val body = ScrollView(this@MainActivity).apply {
            isVerticalScrollBarEnabled = false
            addView(list)
        }
        val dialog = AlertDialog.Builder(this@MainActivity).setTitle("Choose an action").setView(body).create()
        val tasksOn = TasksModule.isActive(this@MainActivity)
        Effect.entries.forEach { effect ->
            if (effect == Effect.TASK && !tasksOn) {
                list.addView(option(effect.label, "Turn on Tasks in the Tasks tab first", effect.icon, Tone.line, Tone.secondary) {
                    Toast.makeText(this@MainActivity, "Turn on Tasks in the Tasks tab first", Toast.LENGTH_SHORT).show()
                }.apply { alpha = .6f })
                list.gap(6)
                return@forEach
            }
            val (fill, tint) = effect.colors()
            list.addView(option(effect.label, effect.detail, effect.icon, fill, tint) {
                dialog.dismiss()
                updateDraft {
                    if (this.effect == effect) this else copy(effect = effect, minutes = effect.defaultMinutes)
                }
            })
            list.gap(6)
        }
        dialog.show()
    }

    private fun openChain() {
        val rule = draft ?: return
        hideKeyboard()
        chainDraft = rule.chain.ifEmpty { rule.pattern.asVibrationBlocks() }
        show()
    }

    private fun closeChain() {
        chainDraft = null
        show()
    }

    private fun showChain() {
        val blocks = chainDraft ?: return
        val rule = draft ?: return
        lateinit var apply: View

        fun updateButton(current: List<VibrationBlock>) {
            apply.isEnabled = current.any { it.type != VibrationBlockType.PAUSE }
            apply.alpha = if (apply.isEnabled) 1f else .5f
        }

        content.addView(VibrationChainEditor(
            activity = this,
            initial = blocks,
            onChange = { current ->
                chainDraft = current
                updateButton(current)
            },
            onTest = { current -> Buzzer.vibrate(this, current.waveform(), rule.strength) },
            onPresets = ::choosePattern,
        ))
        apply = footer("Use pattern") {
            val current = chainDraft ?: return@footer
            chainDraft = null
            updateDraft { copy(chain = current) }
        }
        updateButton(blocks)
    }

    private fun choosePattern() {
        val pattern = draft?.pattern ?: return
        val choices = Preset.entries
        choose("Vibration pattern", choices.map { if (it == Preset.CUSTOM) "Custom pulses" else it.label }, choices.indexOf(pattern.preset)) {
            val choice = choices[it]
            if (choice == Preset.CUSTOM) editPulses(pattern)
            else {
                chainDraft = null
                updateDraft { copy(pattern = pattern.copy(preset = choice), chain = emptyList()) }
            }
        }
    }

    private fun chooseStrength() {
        val strength = draft?.strength ?: return
        val choices = VibrationStrength.entries
        choose("Vibration strength", choices.map { it.label }, choices.indexOf(strength)) { selected ->
            updateDraft { copy(strength = choices[selected]) }
        }
    }

    private fun editPulses(pattern: PatternSpec) = with(ui) {
        val fields = column().apply { padding(this, 22, 14) }

        fun field(label: String, initial: Long, range: LongRange): EditText {
            fields.addView(text(label, 14, bold = true))
            val number = input(initial.toString(), "${range.first}–${range.last}").apply {
                inputType = InputType.TYPE_CLASS_NUMBER
                setSelectAllOnFocus(true)
                contentDescription = label
                filters = arrayOf(android.text.InputFilter.LengthFilter(range.last.toString().length))
                background = shape(Tone.background, 12, Tone.line)
                padding(this, 12, 9)
                minHeight = dp(46)
            }
            fields.gap(6)
            fields.addView(number)
            fields.gap(11)
            return number
        }

        val pulseRange = 10L..5000L
        val gapRange = 0L..5000L
        val countRange = 1L..10L
        val pulse = field("Pulse length (ms)", pattern.onMs, pulseRange)
        val gap = field("Pause between pulses (ms)", pattern.offMs, gapRange)
        val count = field("Number of pulses", pattern.pulses.toLong(), countRange)

        val dialog = AlertDialog.Builder(this@MainActivity).setTitle("Custom pulses")
            .setView(ScrollView(this@MainActivity).apply { addView(fields) })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Apply", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val values = listOf(pulse to pulseRange, gap to gapRange, count to countRange).map { (control, range) ->
                    val value = control.text.toString().toLongOrNull()?.takeIf { it in range }
                    control.error = if (value == null) "Enter ${range.first}–${range.last}" else null
                    value
                }
                val (on, off, repeats) = values
                if (on != null && off != null && repeats != null) {
                    dialog.dismiss()
                    chainDraft = null
                    updateDraft { copy(pattern = PatternSpec(Preset.CUSTOM, on, off, repeats.toInt()), chain = emptyList()) }
                }
            }
        }
        dialog.show()
    }

    private fun openSourceAlertSettings(apps: Set<String>) {
        fun open(pkg: String) {
            startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, pkg))
        }
        when (apps.size) {
            0 -> {
                val notifications = Intent("android.settings.NOTIFICATION_SETTINGS")
                startActivity(if (notifications.resolveActivity(packageManager) != null) notifications else Intent(Settings.ACTION_SETTINGS))
            }
            1 -> open(apps.first())
            else -> {
                val packages = apps.sortedBy(::appLabel)
                choose("App notification settings", packages.map(::appLabel), -1) { open(packages[it]) }
            }
        }
    }

    private fun chooseSchedule() {
        val rule = draft ?: return
        val options = if (rule.start == null) arrayOf("Set time window") else arrayOf("Change time window", "Any time")
        AlertDialog.Builder(this).setTitle("Time window").setItems(options) { _, which ->
            if (which == 1) updateDraft { copy(start = null, end = null) }
            else pickTime("Starts at", rule.start ?: 9 * 60) { from ->
                pickTime("Ends at", rule.end ?: 17 * 60) { until ->
                    if (from == until) Toast.makeText(this, "Choose a different end time", Toast.LENGTH_SHORT).show()
                    else updateDraft { copy(start = from, end = until) }
                }
            }
        }.show()
    }

    private fun pickTime(title: String, minutes: Int, selected: (Int) -> Unit) =
        TimePickerDialog(this, { _, hour, minute -> selected(hour * 60 + minute) }, minutes / 60, minutes % 60,
            android.text.format.DateFormat.is24HourFormat(this)).apply { setTitle(title) }.show()

    private fun timeLabel(minutes: Int): String = clock.format(Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, minutes / 60)
        set(Calendar.MINUTE, minutes % 60)
    }.time)

    private fun ruleMenu(view: View) {
        val rule = draft ?: return
        val rules = settings.rules
        val index = rules.indexOfFirst { it.id == rule.id }
        if (index < 0) return
        val popup = android.widget.PopupMenu(this, view)
        if (index > 0) popup.menu.add(0, 1, 0, "Move up")
        if (index < rules.lastIndex) popup.menu.add(0, 2, 1, "Move down")
        popup.menu.add(0, 3, 2, "Duplicate")
        popup.menu.add(0, 4, 3, "Delete rule")
        popup.setOnMenuItemClickListener {
            when (it.itemId) {
                1, 2 -> {
                    val target = if (it.itemId == 1) index - 1 else index + 1
                    settings.rules = rules.toMutableList().apply { add(target, removeAt(index)) }
                    Toast.makeText(this, "Moved to position ${target + 1}", Toast.LENGTH_SHORT).show()
                }
                3 -> openEditor(rule.copy(id = java.util.UUID.randomUUID().toString()))
                4 -> AlertDialog.Builder(this).setTitle("Delete this rule?")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Delete") { _, _ ->
                        settings.rules = settings.rules.filterNot { saved -> saved.id == rule.id }
                        finishEditor()
                    }.show()
            }
            true
        }
        popup.show()
    }

    private fun choose(title: String, choices: List<String>, index: Int, selected: (Int) -> Unit) {
        hideKeyboard()
        AlertDialog.Builder(this).setTitle(title)
            .setSingleChoiceItems(choices.toTypedArray(), index) { dialog, which ->
                dialog.dismiss()
                selected(which)
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun updateDraft(change: Rule.() -> Rule) {
        val current = draft ?: return
        hideKeyboard()
        draft = current.change()
        show(scroll.scrollY)
    }

    private fun closePicker() {
        hideKeyboard()
        picking = false
        show()
    }

    private fun showApps(): Unit = with(ui) {
        val rule = draft ?: return@with
        val selected = rule.apps.toMutableSet()
        val appList = (selected + installed).distinct()
        val reset = button("Any app", "apps") {
            draft = draft?.copy(apps = emptySet())
            closePicker()
        }
        val results = column()
        val count = text("", 13, Tone.secondary)
        val search = searchBox("Search apps", appQuery)
        var limit = 65

        fun refresh(query: String) {
            results.removeAllViews()
            val matching = appList.filter { pkg ->
                appLabel(pkg).contains(query, true) || pkg.contains(query, true)
            }
            count.text = if (selected.isEmpty()) "Any app" else "${selected.size} selected"
            if (matching.isEmpty()) results.addView(emptyCard(
                if (query.isBlank()) "Loading apps…" else "No matching apps", "apps",
            ))
            matching.take(limit).forEach { pkg ->
                val name = appLabel(pkg)
                results.addView(panel().apply {
                    addView(row().apply {
                        padding(this, 12, 4)
                        addView(appTile(pkg, 35))
                        gap(11)
                        weight(text(name, 14, bold = true).apply {
                            maxLines = 2
                            ellipsize = TextUtils.TruncateAt.END
                        })
                        val choice = CheckBox(this@MainActivity).apply {
                            isChecked = pkg in selected
                            contentDescription = "Select $name"
                            minWidth = dp(48)
                            minHeight = dp(48)
                            setOnCheckedChangeListener { _, checked ->
                                if (checked) selected.add(pkg) else selected.remove(pkg)
                                draft = draft?.copy(apps = selected.toSet())
                                count.text = if (selected.isEmpty()) "Any app" else "${selected.size} selected"
                            }
                        }
                        addView(choice)
                        ripple(this, 18) { choice.isChecked = !choice.isChecked }
                    })
                })
                results.gap(5)
            }
            if (matching.size > limit) results.addView(button("Show more apps") {
                limit += 65
                refresh(search.second.text.toString())
            })
        }

        content.addView(search.first)
        content.gap(10)
        content.addView(row().apply { weight(count); addView(reset) })
        content.gap(9)
        content.addView(results)
        search.second.watching { query ->
            appQuery = query
            limit = 65
            refresh(query.trim())
        }
        refresh(appQuery.trim())
        footer("Done", ::closePicker)
    }

    private fun input(value: String, placeholder: String) = EditText(this).apply {
        setSingleLine(true)
        setText(value)
        hint = placeholder
        textSize = 14f
        setTextColor(Tone.ink)
        setHintTextColor(Tone.secondary)
        background = null
        setPadding(0, ui.dp(5), 0, ui.dp(5))
        minHeight = ui.dp(36)
    }

    private fun EditText.watching(change: (String) -> Unit) {
        addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = change(s.toString())
            override fun afterTextChanged(s: android.text.Editable?) = Unit
        })
    }

    private fun searchBox(placeholder: String, initial: String) = with(ui) {
        val field = input(initial, placeholder)
        val box = row().apply {
            padding(this, 14, 2)
            minimumHeight = dp(50)
            background = shape(Tone.white, 16, Tone.line)
            addView(glyph("search", Tone.secondary), LinearLayout.LayoutParams(dp(19), dp(19)))
            gap(10)
            weight(field)
        }
        box to field
    }

    private fun appLabel(pkg: String) = appNames.getOrPut(pkg) { reminderAppLabel(this, pkg) }

    private fun ruleApps(rule: Rule): String {
        if (rule.apps.isEmpty()) return "Any app"
        val names = rule.apps.map(::appLabel).sortedWith(String.CASE_INSENSITIVE_ORDER)
        return if (names.size <= 3) names.joinToString(", ") else "${names.take(2).joinToString(", ")} +${names.size - 2}"
    }

    private fun appTile(pkg: String, size: Int): View = with(ui) {
        val icon = appIcons.get(pkg)?.newDrawable(resources) ?: runCatching {
            packageManager.getApplicationIcon(pkg).also { image ->
                image.constantState?.let { appIcons.put(pkg, it) }
            }
        }.getOrNull()
        if (icon == null) return@with tile("apps", Tone.blue, Tone.navy, size)
        ImageView(this@MainActivity).apply {
            setImageDrawable(icon)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
        }
    }

    private fun showHistory(): Unit = with(ui) {
        content.addView(heading("History"))
        content.gap(6)
        content.addView(text(if (settings.historyEnabled) "Recent notifications on this device" else "History recording is off", 13, Tone.secondary))
        content.gap(16)
        val search = searchBox("Search notifications", historyQuery)
        content.addView(search.first)
        content.gap(6)
        content.addView(row().apply {
            addView(chip("All", !onlyHandled) { onlyHandled = false; historyLimit = 60; show() })
            gap(8)
            addView(chip("Handled", onlyHandled) { onlyHandled = true; historyLimit = 60; show() })
        })
        content.gap(8)
        val list = column()
        historyPanel = list
        content.addView(list)
        entries = log.entries()
        fillHistory(list)
        search.second.watching {
            historyQuery = it
            historyLimit = 60
            fillHistory(list)
        }
        if (visible) root.postDelayed(refreshHistory, 2500)
    }

    private fun fillHistory(list: LinearLayout): Unit = with(ui) {
        val query = historyQuery.trim()
        val matches = entries.filter { entry ->
            (!onlyHandled || entry.outcome != "Received") &&
                (query.isBlank() || listOf(entry.title, entry.body, appLabel(entry.app)).any { it.contains(query, true) })
        }
        list.removeAllViews()
        if (matches.isEmpty()) {
            list.addView(emptyCard(
                when {
                    !settings.historyEnabled && entries.isEmpty() -> "History is off"
                    query.isNotBlank() || onlyHandled -> "No matching notifications"
                    else -> "No notifications yet"
                }, "history",
            ))
            return@with
        }
        var previousDay: String? = null
        matches.take(historyLimit).forEach { entry ->
            val at = Date(entry.time)
            val day = if (android.text.format.DateUtils.isToday(entry.time)) "Today" else date.format(at)
            if (day != previousDay) {
                if (previousDay != null) list.gap(10)
                list.addView(section(day))
                list.gap(9)
                previousDay = day
            }
            list.addView(historyCard(entry, at))
            list.gap(7)
        }
        if (matches.size > historyLimit) list.addView(button("Show more") {
            historyLimit += 60
            fillHistory(list)
        })
    }

    private fun historyCard(entry: LogEntry, at: Date) = with(ui) {
        panel().apply {
            padding(this, 13, 12)
            addView(row().apply {
                addView(appTile(entry.app, 24))
                gap(8)
                weight(text(appLabel(entry.app), 12, Tone.secondary, true).apply {
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                })
                gap(8)
                addView(text(clock.format(at), 11, Tone.secondary))
            })
            gap(7)
            addView(text(entry.title.ifBlank { entry.body.ifBlank { "Notification" } }, 15, bold = true).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            })
            if (entry.title.isNotBlank() && entry.body.isNotBlank()) {
                gap(4)
                addView(text(entry.body, 13, Tone.secondary).apply {
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                })
            }
            if (entry.outcome != "Received") {
                gap(8)
                val badge = text(entry.outcome, 11, Tone.violet, true).apply {
                    padding(this, 8, 5)
                    background = shape(Tone.lavender, 10)
                }
                addView(badge, LinearLayout.LayoutParams(-2, -2))
            }
            ripple(this, 22) { historyDetails(entry) }
        }
    }

    private fun historyDetails(entry: LogEntry) {
        hideKeyboard()
        val message = listOf(entry.title, entry.body, "${date.format(Date(entry.time))} · ${clock.format(Date(entry.time))}", entry.outcome)
            .filter(String::isNotBlank).joinToString("\n\n")
        AlertDialog.Builder(this).setTitle(appLabel(entry.app)).setMessage(message)
            .setNegativeButton("Close", null)
            .setPositiveButton("Create rule") { _, _ -> openEditor(Rule(apps = setOf(entry.app))) }
            .show()
    }

    private fun showSettings(): Unit = with(ui) {
        content.addView(heading("Settings"))
        content.gap(18)
        content.addView(section("Notification controls"))
        content.gap(9)
        val granted = manager.isNotificationListenerAccessGranted(component)
        content.addView(option(
            "Notification access", if (granted) "Enabled" else "Disabled", "bell",
            if (granted) Tone.mint else Tone.peach, if (granted) Tone.green else Tone.brown, ::openAccess,
        ))
        content.gap(8)
        content.addView(switchCard(
            "Pause all rules", if (settings.paused) "On" else "Off",
            "rules", Tone.lavender, Tone.violet, settings.paused,
        ) { paused -> settings.paused = paused; show(scroll.scrollY) })
        content.gap(8)
        content.addView(option(
            "Reminder notifications", if (manager.areNotificationsEnabled()) "Allowed" else "Disabled",
            "clock", Tone.blue, Tone.navy, ::requestReminderAccess,
        ))
        content.gap(8)
        content.addView(option("Vibration & calls", "Per-app patterns and incoming calls", "vibrate",
            Tone.lavender, Tone.violet) { startActivity(Intent(this@MainActivity, SettingsActivity::class.java)) })

        content.gap(21)
        content.addView(section("History"))
        content.gap(9)
        content.addView(switchCard(
            "Save notification history", "Up to 500 notifications, stored on device",
            "history", Tone.mint, Tone.green, settings.historyEnabled,
        ) { enabled -> settings.historyEnabled = enabled })
        content.gap(8)
        content.addView(option("Clear history", null, "close", Tone.pink, Tone.rose) {
            AlertDialog.Builder(this@MainActivity).setTitle("Clear notification history?")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear") { _, _ ->
                    log.clear()
                    entries = emptyList()
                    Toast.makeText(this@MainActivity, "History cleared", Toast.LENGTH_SHORT).show()
                }.show()
        })
    }

    private fun showTasks(): Unit = with(ui) {
        content.addView(heading("Tasks"))
        content.gap(18)
        val setup = TasksModule.setup(this@MainActivity)
        if (setup == null) showTasksSetup() else {
            content.addView(infoCard(
                "Tasks is on", "${setup.provider.label} · ${setup.model}", "check", Tone.mint, Tone.green,
            ))
            val status = TasksModule.status(this@MainActivity)
            if (status.keyRejected || status.error != null) {
                content.gap(8)
                content.addView(infoCard(
                    if (status.keyRejected) "API key rejected" else "Last run had a problem",
                    (status.error ?: "") + if (status.keyRejected) " Turn Tasks off and paste a new key." else " Stillbell will try again.",
                    "close", Tone.pink, Tone.rose,
                ))
            }
            content.gap(8)
            val waiting = TasksModule.pendingCount(this@MainActivity)
            content.addView(option(
                "Waiting for the agent",
                when (waiting) {
                    0 -> if (status.lastRun > 0) "Nothing waiting. Last run ${clock.format(Date(status.lastRun))}" +
                        (if (status.created > 0) ", ${status.created} new" else "") + "."
                    else "Notifications matched by a Make task rule queue here for a couple of minutes, then go to ${setup.provider.label} together."
                    1 -> "1 notification. Tap to send now."
                    else -> "$waiting notifications. Tap to send now."
                },
                "stack", Tone.blue, Tone.navy,
            ) {
                TasksModule.sendNow(this@MainActivity)
                Toast.makeText(this@MainActivity, "Sending when the network is available", Toast.LENGTH_SHORT).show()
            })
            content.gap(8)
            val calendarOn = TaskCalendar.enabled(this@MainActivity)
            content.addView(switchCard(
                "Add events to calendar",
                if (calendarOn) "Appointments with a clear date and time go straight into your calendar"
                else "Appointments with a clear date and time go into your calendar. Asks for calendar access.",
                "calendar", Tone.mint, Tone.green, calendarOn,
            ) { on ->
                if (!on) {
                    TasksModule.setCalendarOn(this@MainActivity, false)
                    show(scroll.scrollY)
                } else if (TaskCalendar.permitted(this@MainActivity)) {
                    TasksModule.setCalendarOn(this@MainActivity, true)
                    show(scroll.scrollY)
                } else requestPermissions(TaskCalendar.PERMISSIONS, CALENDAR_REQUEST)
            })
            content.gap(8)
            val assistant = TasksModule.assistant(this@MainActivity)
            content.addView(option(
                "Ask ${assistant.label}",
                "Tasks with work for an assistant get a button that opens ${assistant.label} with the request ready. Tap to change.",
                "spark", Tone.lavender, Tone.violet,
            ) {
                val all = Assistant.entries
                AlertDialog.Builder(this@MainActivity).setTitle("Hand requests to")
                    .setSingleChoiceItems(all.map { it.label }.toTypedArray(), all.indexOf(assistant)) { dialog, which ->
                        TasksModule.setAssistant(this@MainActivity, all[which])
                        dialog.dismiss()
                        show(scroll.scrollY)
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            })
            content.gap(21)
            if (!manager.areNotificationsEnabled()) {
                content.gap(8)
                content.addView(option("Allow task reminders", "Notifications are off, so reminders can't be shown",
                    "bell", Tone.peach, Tone.brown, ::requestReminderAccess))
            }
            val tasks = TasksModule.tasks(this@MainActivity)
            if (tasks.isEmpty()) {
                content.gap(21)
                content.addView(emptyCard("No tasks yet. Add a Make task rule in Rules.", "check"))
            }
            taskGroups(tasks).forEach { (title, group) ->
                content.gap(21)
                content.addView(section(title))
                content.gap(9)
                group.forEach { task ->
                    content.addView(if (task.status == TaskStatus.DONE) taskCard(task) else swipeable(task, taskCard(task)))
                    content.gap(8)
                }
            }
            content.gap(21)
            content.addView(option("Turn off Tasks", "Deletes your API key. Your tasks stay.", "close", Tone.pink, Tone.rose) {
                AlertDialog.Builder(this@MainActivity).setTitle("Turn off Tasks?")
                    .setMessage("Your API key and any notifications still waiting are deleted from this phone. Your tasks stay.")
                    .setNegativeButton("Cancel", null)
                    .setPositiveButton("Turn off") { _, _ ->
                        TasksModule.deactivate(this@MainActivity)
                        show()
                    }.show()
            })
            tasksSignature = signatureOfTasks()
            root.postDelayed(refreshTasks, 3000)
        }
    }

    private fun showTasksSetup() {
        with(ui) { tasksSetupForm() }
    }

    private fun StillUi.tasksSetupForm() {
        content.addView(infoCard(
            "Turn notifications into a to-do list",
            "Notifications matched by a Make task rule are sent to the AI provider you choose, which turns " +
                "them into tasks with reminders. Nothing leaves your phone until you turn this on.",
            "check", Tone.lavender, Tone.violet,
        ))
        content.gap(21)
        content.addView(section("Provider"))
        content.gap(9)
        content.addView(row().apply {
            Provider.entries.forEach { provider ->
                addView(chip(if (provider.supported) provider.label else "${provider.label} · soon", tasksProvider == provider) {
                    if (!provider.supported) {
                        Toast.makeText(this@MainActivity, "${provider.label} support is coming soon", Toast.LENGTH_SHORT).show()
                        return@chip
                    }
                    val previous = tasksProvider
                    tasksProvider = provider
                    if (tasksModel.isBlank() || tasksModel == previous?.defaultModel) tasksModel = provider.defaultModel
                    show(scroll.scrollY)
                })
                gap(8)
            }
        })
        val provider = tasksProvider ?: return
        content.gap(21)
        content.addView(section("API key"))
        content.gap(9)
        content.addView(panel().apply {
            padding(this, 16, 6)
            addView(input(tasksKey, provider.keyHint).apply {
                contentDescription = "${provider.label} API key"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                watching { tasksKey = it }
            })
        })
        content.gap(21)
        content.addView(section("Model"))
        content.gap(9)
        content.addView(panel().apply {
            padding(this, 16, 6)
            addView(input(tasksModel, if (provider.defaultModel.isEmpty()) "Model name" else provider.defaultModel).apply {
                contentDescription = "Model"
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                watching { tasksModel = it }
            })
        })
        content.gap(8)
        content.addView(button("Choose from your models", "search") { fetchModels(provider) }, LinearLayout.LayoutParams(-1, -2))
        content.gap(8)
        content.addView(text(
            "Your key is encrypted on this phone with Android Keystore and is only ever sent to ${provider.label}.",
            12, Tone.secondary,
        ))
        content.gap(18)
        content.addView(button("Test with a sample notification", "bell") { testSetup(provider) }, LinearLayout.LayoutParams(-1, -2))
        content.gap(8)
        content.addView(button("Turn on Tasks", "check", primary = true) {
            val problem = TasksModule.validate(tasksProvider, tasksModel, tasksKey)
            if (problem != null) {
                Toast.makeText(this@MainActivity, problem, Toast.LENGTH_SHORT).show()
                return@button
            }
            hideKeyboard()
            if (TasksModule.activate(this@MainActivity, provider, tasksModel, tasksKey)) {
                tasksKey = ""
                tasksProvider = null
                tasksModel = ""
                show()
                if (!manager.areNotificationsEnabled()) requestReminderAccess()
            } else Toast.makeText(this@MainActivity, "Couldn't save the key", Toast.LENGTH_SHORT).show()
        }, LinearLayout.LayoutParams(-1, -2))
    }

    /** Runs a blocking provider call off the main thread and shows the result or its error. */
    private fun <T> providerCall(working: String, call: () -> T, done: (T) -> Unit) {
        hideKeyboard()
        val progress = AlertDialog.Builder(this).setMessage(working).setCancelable(false).show()
        Thread {
            val result = runCatching(call)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                progress.dismiss()
                result.onSuccess(done).onFailure { error ->
                    val message = (error as? ProviderException)?.message ?: "Something went wrong: ${error.javaClass.simpleName}"
                    AlertDialog.Builder(this).setTitle("That didn't work").setMessage(message)
                        .setPositiveButton("OK", null).show()
                }
            }
        }.start()
    }

    private fun fetchModels(provider: Provider) {
        if (tasksKey.isBlank()) {
            Toast.makeText(this, "Paste your API key first", Toast.LENGTH_SHORT).show()
            return
        }
        providerCall("Loading models…", { TasksModule.models(provider, tasksKey) }) { models ->
            if (models.isEmpty()) {
                Toast.makeText(this, "No models found for this key", Toast.LENGTH_SHORT).show()
                return@providerCall
            }
            AlertDialog.Builder(this).setTitle("Choose a model")
                .setItems(models.toTypedArray()) { _, index ->
                    tasksModel = models[index]
                    show(scroll.scrollY)
                }.show()
        }
    }

    private fun testSetup(provider: Provider) {
        val problem = TasksModule.validate(provider, tasksModel, tasksKey)
        if (problem != null) {
            Toast.makeText(this, problem, Toast.LENGTH_SHORT).show()
            return
        }
        providerCall("Asking ${provider.label}…", { TasksModule.test(provider, tasksModel, tasksKey) }) { draft ->
            val message = if (draft == null) "The model answered, but didn't make a task from the sample. Try another model."
            else buildString {
                appendLine(draft.title)
                if (draft.notes.isNotBlank()) appendLine(draft.notes)
                appendLine()
                draft.deadline?.let { appendLine("Deadline: ${moment(it)}") }
                draft.remindAt?.let { appendLine("Reminder: ${moment(it)}") }
                if (draft.snoozeAllowed && draft.snoozeOptions.isNotEmpty()) {
                    appendLine("Snooze: " + draft.snoozeOptions.joinToString(", ") { it.label })
                }
                append("Priority: ${draft.priority}")
            }
            AlertDialog.Builder(this).setTitle(if (draft == null) "Connected" else "It works")
                .setMessage(message).setPositiveButton("OK", null).show()
        }
    }

    private fun moment(time: Long) = "${date.format(Date(time))} · ${clock.format(Date(time))}"

    /** Today, Upcoming, Someday, Snoozed, Passed and Done, in the order to work through them. */
    private fun taskGroups(tasks: List<Task>): List<Pair<String, List<Task>>> {
        val endOfToday = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 23); set(Calendar.MINUTE, 59); set(Calendar.SECOND, 59)
        }.timeInMillis
        val open = tasks.filter { it.status == TaskStatus.OPEN }
        return listOf(
            "Today" to open.filter { it.deadline != null && it.deadline!! <= endOfToday },
            "Upcoming" to open.filter { it.deadline != null && it.deadline!! > endOfToday },
            "Someday" to open.filter { it.deadline == null },
            "Snoozed" to tasks.filter { it.status == TaskStatus.SNOOZED }.sortedBy { it.snoozedUntil },
            "Passed" to tasks.filter { it.status == TaskStatus.PASSED },
            "Done" to tasks.filter { it.status == TaskStatus.DONE }.sortedByDescending { it.closedAt },
        ).filter { it.second.isNotEmpty() }
    }

    private fun taskCard(task: Task) = with(ui) {
        val closed = task.status == TaskStatus.PASSED || task.status == TaskStatus.DONE
        val detail = listOfNotNull(
            when (task.status) {
                TaskStatus.SNOOZED -> task.snoozedUntil?.let { "Until ${moment(it)}" } ?: "Snoozed"
                else -> null
            },
            task.deadline?.let { "Due ${moment(it)}" },
            "In calendar".takeIf { task.eventId != null },
            task.sourceApp.takeIf { it.isNotEmpty() }?.let(::appLabel),
        ).joinToString(" · ")
        val high = task.priority == "high" && !closed
        infoCard(
            task.title, detail, if (task.status == TaskStatus.DONE) "check" else "bell",
            if (high) Tone.pink else if (closed) Tone.line else Tone.lavender,
            if (high) Tone.rose else if (closed) Tone.secondary else Tone.violet,
        ).apply {
            if (closed) alpha = .65f
            ripple(this, 22) { taskMenu(task) }
            contentDescription = "${task.title}. $detail"
        }
    }

    /** Completes or dismisses a task and offers Undo for a few seconds. */
    private fun closeTask(task: Task, done: Boolean) {
        if (done) TaskActions.done(this, task.id) else TaskActions.dismiss(this, task.id)
        undoLabel = if (done) "Done: ${task.title}" else "Dismissed: ${task.title}"
        undoAction = { TaskActions.restore(this, task) }
        undoUntil = System.currentTimeMillis() + UNDO_MS
        show(scroll.scrollY)
    }

    private fun undoBar() = with(ui) {
        val action = undoAction ?: return@with
        val left = undoUntil - System.currentTimeMillis()
        if (left <= 0) {
            undoAction = null
            return@with
        }
        root.addView(divider())
        root.addView(row().apply {
            setBackgroundColor(Tone.white)
            setPadding(dp(22), dp(6), dp(14), dp(6))
            weight(text(undoLabel, 13, Tone.ink).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            gap(8)
            addView(button("Undo") {
                undoAction = null
                action()
                show(scroll.scrollY)
            })
        }, LinearLayout.LayoutParams(-1, -2))
        root.postDelayed(clearUndo, left)
    }

    /**
     * Wraps a task card so it can be swiped: right for Done, left for Dismiss. Past 35% of the
     * card's width the action is armed (with a haptic tick); letting go before that springs back.
     * Taps still open the task's menu, and the ScrollView keeps vertical scrolling.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun swipeable(task: Task, card: View): View = with(ui) {
        val doneSide = row().apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(dp(22), 0, dp(22), 0)
            addView(glyph("check", Tone.green), LinearLayout.LayoutParams(dp(20), dp(20)))
            gap(8)
            addView(text("Done", 14, Tone.green, true))
        }
        val dismissSide = row().apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.END
            setPadding(dp(22), 0, dp(22), 0)
            addView(text("Dismiss", 14, Tone.rose, true))
            gap(8)
            addView(glyph("close", Tone.rose), LinearLayout.LayoutParams(dp(20), dp(20)))
        }
        val back = FrameLayout(this@MainActivity).apply {
            visibility = View.INVISIBLE
            addView(doneSide, FrameLayout.LayoutParams(-1, -1))
            addView(dismissSide, FrameLayout.LayoutParams(-1, -1))
        }
        val frame = FrameLayout(this@MainActivity).apply {
            addView(back, FrameLayout.LayoutParams(-1, -1))
            addView(card, FrameLayout.LayoutParams(-1, -2))
        }
        val slop = ViewConfiguration.get(this@MainActivity).scaledTouchSlop
        var startX = 0f
        var startY = 0f
        var dragging = false
        var armed = false
        fun springBack() {
            card.animate().translationX(0f).setDuration(180).withEndAction { back.visibility = View.INVISIBLE }.start()
        }
        card.setOnTouchListener { view, event ->
            val dx = event.rawX - startX
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    dragging = false
                    armed = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = event.rawY - startY
                    if (!dragging && kotlin.math.abs(dx) > slop && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.5f) {
                        dragging = true
                        view.parent.requestDisallowInterceptTouchEvent(true)
                        // Stop the pending tap and the ripple.
                        val cancel = MotionEvent.obtain(event).apply { action = MotionEvent.ACTION_CANCEL }
                        view.onTouchEvent(cancel)
                        cancel.recycle()
                    }
                    if (dragging) {
                        view.translationX = dx
                        back.visibility = View.VISIBLE
                        val right = dx > 0
                        back.background = shape(if (right) Tone.mint else Tone.pink, 22)
                        doneSide.visibility = if (right) View.VISIBLE else View.INVISIBLE
                        dismissSide.visibility = if (right) View.INVISIBLE else View.VISIBLE
                        val over = kotlin.math.abs(dx) > view.width * SWIPE_THRESHOLD
                        if (over != armed) {
                            armed = over
                            if (over) view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                        }
                        (if (right) doneSide else dismissSide).alpha = if (over) 1f else .55f
                    }
                    dragging
                }
                MotionEvent.ACTION_UP -> {
                    if (!dragging) return@setOnTouchListener false
                    dragging = false
                    if (armed) {
                        val done = dx > 0
                        view.animate().translationX(if (done) view.width.toFloat() else -view.width.toFloat())
                            .setDuration(160).withEndAction { closeTask(task, done) }.start()
                    } else springBack()
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        dragging = false
                        springBack()
                    }
                    false
                }
                else -> dragging
            }
        }
        frame
    }

    private fun taskMenu(task: Task) {
        val actions = ArrayList<Pair<String, () -> Unit>>()
        fun add(label: String, run: () -> Unit) { actions += label to run }
        if (task.status == TaskStatus.OPEN || task.status == TaskStatus.SNOOZED) {
            add("Done") { closeTask(task, done = true) }
            TaskActions.nextSnooze(task)?.let { next -> add("Snooze · ${next.label}") { TaskActions.snooze(this, task.id) } }
        } else {
            add("Reopen") { TaskActions.reopen(this, task.id) }
        }
        if (task.status != TaskStatus.DONE) add("Dismiss") { closeTask(task, done = false) }
        if (task.assistantRequest.isNotEmpty()) {
            add("Ask ${TasksModule.assistant(this).label}") { startActivity(Assistant.handoffIntent(this, task.id)) }
        }
        val event = task.eventProposal
        val eventId = task.eventId?.takeIf { TaskActions.inCalendar(this, task) }
        if (eventId != null) {
            add("Open in calendar") { runCatching { startActivity(TaskCalendar.viewIntent(eventId)) } }
            if (task.eventOwned) add("Remove from calendar") { TaskActions.removeEvent(this, task.id) }
        } else if (event != null) {
            add("Add to calendar") {
                val added = TaskCalendar.permitted(this) && TaskActions.addEvent(this, task.id, appLabel(task.sourceApp))
                if (!added) runCatching { startActivity(TaskCalendar.insertIntent(event, task.notes)) }
            }
        }
        val source = task.sourceApp.takeIf { it.isNotEmpty() }?.let { packageManager.getLaunchIntentForPackage(it) }
        if (source != null) add("Open ${appLabel(task.sourceApp)}") { startActivity(source) }
        val message = listOfNotNull(
            task.notes.takeIf { it.isNotBlank() },
            task.deadline?.let { "Due ${moment(it)}" },
            task.remindAt?.let { "Reminder ${moment(it)}" },
            event?.let { "Event: ${it.title}, ${moment(it.start)}" + if (it.certain) "" else " (time is a guess)" },
            task.assistantRequest.takeIf { it.isNotEmpty() }?.let { "\nRequest for ${TasksModule.assistant(this).label}:\n$it" },
            "Snoozed ${task.snoozeCount} of ${TaskActions.MAX_SNOOZES} times".takeIf { task.snoozeCount > 0 },
        ).joinToString("\n")
        val dialog = AlertDialog.Builder(this).setTitle(task.title)
        if (message.isNotEmpty()) dialog.setMessage(message)
        // Items and a message can't share an AlertDialog, so actions go in a list of buttons.
        val list = ui.column().apply { ui.padding(this, 17, 4) }
        val shown = dialog.setView(list).setNegativeButton("Close", null).create()
        actions.forEach { (label, run) ->
            list.addView(ui.button(label) {
                shown.dismiss()
                run()
                show(scroll.scrollY)
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(8) })
        }
        shown.show()
    }

    private fun infoCard(title: String, detail: String, icon: String, fill: Int, tint: Int) = with(ui) {
        panel().apply {
            addView(row().apply {
                padding(this, 13, 11)
                addView(tile(icon, fill, tint))
                gap(12)
                weight(column().apply {
                    addView(text(title, 15, bold = true))
                    if (detail.isNotBlank()) {
                        gap(4)
                        addView(text(detail, 12, Tone.secondary))
                    }
                })
            })
        }
    }

    private fun switchCard(
        title: String, detail: String, icon: String, fill: Int, tint: Int, on: Boolean, change: (Boolean) -> Unit,
    ) = with(ui) {
        panel().apply {
            addView(row().apply {
                padding(this, 13, 9)
                addView(tile(icon, fill, tint))
                gap(12)
                weight(column().apply {
                    addView(text(title, 14, bold = true))
                    gap(4)
                    addView(text(detail, 12, Tone.secondary))
                })
                gap(4)
                addView(toggle(on, title, change))
            })
        }
    }

    private fun requestReminderAccess() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !getPreferences(Context.MODE_PRIVATE).getBoolean("reminder_prompt_shown", false)
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            return
        }
        startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1) {
            getPreferences(Context.MODE_PRIVATE).edit().putBoolean("reminder_prompt_shown", true).apply()
            show(scroll.scrollY)
        }
        if (requestCode == CALENDAR_REQUEST) {
            val granted = TaskCalendar.permitted(this)
            TasksModule.setCalendarOn(this, granted)
            if (!granted) Toast.makeText(this, "Calendar access is off. Allow it in Settings › Apps › Stillbell.", Toast.LENGTH_LONG).show()
            show(scroll.scrollY)
        }
    }

    private companion object {
        const val UNDO_MS = 5000L
        const val CALENDAR_REQUEST = 2
        const val SWIPE_THRESHOLD = .35f
    }
}
