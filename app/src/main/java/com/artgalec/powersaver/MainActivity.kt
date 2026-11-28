package com.artgalec.powersaver

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import com.google.android.material.textfield.TextInputEditText
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.InputStreamReader
import kotlin.concurrent.thread

data class AppItem(
    val name: String,
    val packageName: String,
    val icon: Drawable,
    var isRestricted: Boolean,
    val isProtected: Boolean
)

class MainActivity : AppCompatActivity() {

    private lateinit var tvStatsTitle: TextView
    private lateinit var tvStatsSub: TextView
    private lateinit var btnRestrictAll: MaterialButton
    private lateinit var btnRestoreAll: MaterialButton
    private lateinit var btnRefresh: MaterialButton
    private lateinit var btnSettings: MaterialButton
    private lateinit var etSearch: TextInputEditText
    private lateinit var tabFilter: TabLayout
    private lateinit var rvApps: RecyclerView

    private val allApps = mutableListOf<AppItem>()
    private val filteredApps = mutableListOf<AppItem>()
    private lateinit var adapter: AppsAdapter

    private var currentTab = 0 // 0 = Все, 1 = Ограниченные, 2 = Неограниченные
    private var searchQuery = ""
    private var hasRoot = false

    // Защищённые системно-важные пакеты (исключены из кнопки "Ограничить все")
    private val protectedPackages = setOf(
        "com.topjohnwu.magisk",
        "io.github.vvb2060.magisk",
        "com.google.android.gms",
        "com.huawei.health"
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatsTitle = findViewById(R.id.tvStatsTitle)
        tvStatsSub = findViewById(R.id.tvStatsSub)
        btnRestrictAll = findViewById(R.id.btnRestrictAll)
        btnRestoreAll = findViewById(R.id.btnRestoreAll)
        btnRefresh = findViewById(R.id.btnRefresh)
        btnSettings = findViewById(R.id.btnSettings)
        etSearch = findViewById(R.id.etSearch)
        tabFilter = findViewById(R.id.tabFilter)
        rvApps = findViewById(R.id.rvApps)

        adapter = AppsAdapter(
            items = filteredApps,
            onAppClick = { app -> openTargetApp(app.packageName) },
            onToggleRestrict = { app, restrict -> toggleSingleApp(app, restrict) }
        )

        rvApps.layoutManager = LinearLayoutManager(this)
        rvApps.adapter = adapter

        btnRefresh.setOnClickListener { loadAppsState() }
        btnRestrictAll.setOnClickListener { batchRestrict(true) }
        btnRestoreAll.setOnClickListener { batchRestrict(false) }
        btnSettings.setOnClickListener { showPowerSettingsDialog() }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString()?.trim()?.lowercase() ?: ""
                applyFilters()
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })

        tabFilter.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab?) {
                currentTab = tab?.position ?: 0
                applyFilters()
            }
            override fun onTabUnselected(tab: TabLayout.Tab?) {}
            override fun onTabReselected(tab: TabLayout.Tab?) {}
        })

        loadAppsState()
    }

    private fun getPrefs() = getSharedPreferences("powersaver_cfg", Context.MODE_PRIVATE)
    private fun isStrictMode(): Boolean = getPrefs().getBoolean("strict_mode", true)
    private fun isForceStopEnabled(): Boolean = getPrefs().getBoolean("force_stop", false)
    private fun isShowSystemEnabled(): Boolean = getPrefs().getBoolean("show_system", false)
    private fun isOpenLaunchMode(): Boolean = getPrefs().getBoolean("open_app_directly", false)

    private fun loadAppsState() {
        tvStatsTitle.text = "Сканирование..."
        tvStatsSub.text = "Запрос прав суперпользователя..."
        setButtonsEnabled(false)

        thread {
            val rootCheck = runRootScript("id")
            hasRoot = rootCheck.contains("uid=0")

            val restrictedSet = if (hasRoot) fetchRestrictedPackages() else emptySet()
            val pm = packageManager
            val showSystem = isShowSystemEnabled()
            val installed = pm.getInstalledApplications(0)

            val loaded = mutableListOf<AppItem>()
            for (info in installed) {
                val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                if (!showSystem && isSystem) continue
                if (info.packageName == packageName) continue

                val label = try {
                    info.loadLabel(pm).toString()
                } catch (_: Exception) {
                    info.packageName
                }
                val icon = try {
                    info.loadIcon(pm)
                } catch (_: Exception) {
                    pm.defaultActivityIcon
                }

                val isRestricted = restrictedSet.contains(info.packageName)
                val isProtected = protectedPackages.contains(info.packageName)
                loaded.add(AppItem(label, info.packageName, icon, isRestricted, isProtected))
            }

            loaded.sortWith(compareBy({ !it.isRestricted }, { it.name.lowercase() }))

            runOnUiThread {
                allApps.clear()
                allApps.addAll(loaded)
                updateStatsHeader()
                applyFilters()
                setButtonsEnabled(true)

                if (!hasRoot) {
                    Toast.makeText(this, "Root не получен! Выдайте права в Magisk.", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun fetchRestrictedPackages(): Set<String> {
        val result = mutableSetOf<String>()
        // Надёжное чтение через dumpsys appops для всех приложений
        val out = runRootScript("cmd appops query-op --user 0 RUN_ANY_IN_BACKGROUND ignore 2>/dev/null || dumpsys appops | grep -B 2 'RUN_ANY_IN_BACKGROUND: ignore' | grep 'Package ' | awk '{print \$2}' | tr -d ':'")
        out.lines().forEach { line ->
            val pkg = line.trim()
            if (pkg.isNotEmpty() && pkg.contains(".") && !pkg.contains(" ")) {
                result.add(pkg)
            }
        }
        return result
    }

    private fun applyFilters() {
        filteredApps.clear()
        for (app in allApps) {
            val matchesTab = when (currentTab) {
                1 -> app.isRestricted
                2 -> !app.isRestricted
                else -> true
            }
            val matchesQuery = searchQuery.isEmpty() ||
                    app.name.lowercase().contains(searchQuery) ||
                    app.packageName.lowercase().contains(searchQuery)

            if (matchesTab && matchesQuery) {
                filteredApps.add(app)
            }
        }
        adapter.notifyDataSetChanged()
    }

    private fun updateStatsHeader() {
        val total = allApps.size
        val restricted = allApps.count { it.isRestricted }
        val active = total - restricted
        tvStatsTitle.text = "Ограничено: $restricted из $total"
        val rootText = if (hasRoot) "Root: OK" else "Root: НЕТ"
        val modeText = if (isStrictMode()) "Жёсткий" else "Мягкий"
        tvStatsSub.text = "Неограничено: $active • $rootText • Режим: $modeText"
    }

    private fun toggleSingleApp(app: AppItem, restrict: Boolean) {
        if (!hasRoot) {
            Toast.makeText(this, "Нет прав Root (проверьте Magisk)", Toast.LENGTH_SHORT).show()
            adapter.notifyDataSetChanged()
            return
        }

        thread {
            val script = buildCommandsForPackage(app.packageName, restrict)
            runRootScript(script)

            runOnUiThread {
                app.isRestricted = restrict
                updateStatsHeader()
                applyFilters()
            }
        }
    }

    private fun batchRestrict(restrict: Boolean) {
        if (!hasRoot) {
            Toast.makeText(this, "Нет прав Root (проверьте Magisk)", Toast.LENGTH_SHORT).show()
            return
        }

        setButtonsEnabled(false)
        tvStatsTitle.text = if (restrict) "Применяем ограничения..." else "Снимаем ограничения..."

        thread {
            val sb = StringBuilder()
            var count = 0
            for (app in allApps) {
                if (restrict && app.isProtected) continue
                if (app.isRestricted != restrict) {
                    sb.append(buildCommandsForPackage(app.packageName, restrict)).append("\n")
                    app.isRestricted = restrict
                    count++
                }
            }

            if (sb.isNotEmpty()) {
                runRootScript(sb.toString())
            }

            runOnUiThread {
                setButtonsEnabled(true)
                updateStatsHeader()
                applyFilters()
                Toast.makeText(this, "Готово! Обработано: $count", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun buildCommandsForPackage(pkg: String, restrict: Boolean): String {
        val cmds = mutableListOf<String>()
        if (restrict) {
            cmds.add("cmd appops set $pkg RUN_IN_BACKGROUND ignore >/dev/null 2>&1")
            cmds.add("cmd appops set $pkg RUN_ANY_IN_BACKGROUND ignore >/dev/null 2>&1")
            if (isStrictMode()) {
                cmds.add("am set-standby-bucket $pkg restricted >/dev/null 2>&1")
            } else {
                cmds.add("am set-standby-bucket $pkg rare >/dev/null 2>&1")
            }
            if (isForceStopEnabled()) {
                cmds.add("am force-stop $pkg >/dev/null 2>&1")
            }
        } else {
            cmds.add("cmd appops set $pkg RUN_IN_BACKGROUND allow >/dev/null 2>&1")
            cmds.add("cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow >/dev/null 2>&1")
            cmds.add("am set-standby-bucket $pkg active >/dev/null 2>&1")
        }
        return cmds.joinToString("; ")
    }

    // Переход на ограничиваемое приложение или в его системные настройки
    private fun openTargetApp(pkg: String) {
        try {
            if (isOpenLaunchMode()) {
                val launchIntent = packageManager.getLaunchIntentForPackage(pkg)
                if (launchIntent != null) {
                    startActivity(launchIntent)
                    return
                }
            }
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.fromParts("package", pkg, null)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (_: Exception) {
            Toast.makeText(this, "Не удалось открыть $pkg", Toast.LENGTH_SHORT).show()
        }
    }

    // Настройки энергосбережения
    private fun showPowerSettingsDialog() {
        val prefs = getPrefs()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(56, 28, 56, 12)
        }

        val tvMode = TextView(this).apply {
            text = "Режим ограничения фоновой работы:"
            textSize = 15f
            setPadding(0, 0, 0, 8)
        }
        container.addView(tvMode)

        val radioGroup = RadioGroup(this)
        val rbStrict = RadioButton(this).apply {
            text = "Жёсткий (Restricted + AppOps Ignore)"
            id = View.generateViewId()
        }
        val rbBalanced = RadioButton(this).apply {
            text = "Сбалансированный (Rare + AppOps Ignore)"
            id = View.generateViewId()
        }
        radioGroup.addView(rbStrict)
        radioGroup.addView(rbBalanced)
        if (isStrictMode()) rbStrict.isChecked = true else rbBalanced.isChecked = true
        container.addView(radioGroup)

        val cbForceStop = CheckBox(this).apply {
            text = "Останавливать процесс (force-stop) при ограничении"
            isChecked = isForceStopEnabled()
        }
        container.addView(cbForceStop)

        val cbShowSystem = CheckBox(this).apply {
            text = "Показывать системные приложения в списке"
            isChecked = isShowSystemEnabled()
        }
        container.addView(cbShowSystem)

        val cbDirectLaunch = CheckBox(this).apply {
            text = "По клику запускать само приложение (иначе — экран «О приложении»)"
            isChecked = isOpenLaunchMode()
        }
        container.addView(cbDirectLaunch)

        val btnSystemBattery = MaterialButton(this).apply {
            text = "Системные настройки батареи"
            setOnClickListener {
                try {
                    startActivity(Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS))
                } catch (_: Exception) {}
            }
        }
        container.addView(btnSystemBattery)

        MaterialAlertDialogBuilder(this)
            .setTitle("Настройки энергосбережения")
            .setView(container)
            .setPositiveButton("Сохранить") { _, _ ->
                val oldShowSystem = isShowSystemEnabled()
                prefs.edit()
                    .putBoolean("strict_mode", rbStrict.isChecked)
                    .putBoolean("force_stop", cbForceStop.isChecked)
                    .putBoolean("show_system", cbShowSystem.isChecked)
                    .putBoolean("open_app_directly", cbDirectLaunch.isChecked)
                    .apply()

                updateStatsHeader()
                if (oldShowSystem != cbShowSystem.isChecked) {
                    loadAppsState()
                }
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun setButtonsEnabled(enabled: Boolean) {
        btnRestrictAll.isEnabled = enabled
        btnRestoreAll.isEnabled = enabled
        btnRefresh.isEnabled = enabled
    }

    // Единое безопасное выполнение команд в одной root-сессии без падений
    private fun runRootScript(script: String): String {
        return try {
            val process = Runtime.getRuntime().exec("su")
            val os = DataOutputStream(process.outputStream)
            os.write(script.toByteArray(Charsets.UTF_8))
            os.write("\nexit\n".toByteArray(Charsets.UTF_8))
            os.flush()

            val reader = BufferedReader(InputStreamReader(process.inputStream))
            val output = StringBuilder()
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                output.append(line).append("\n")
            }
            process.waitFor()
            output.toString()
        } catch (_: Exception) {
            ""
        }
    }

    class AppsAdapter(
        private val items: List<AppItem>,
        private val onAppClick: (AppItem) -> Unit,
        private val onToggleRestrict: (AppItem, Boolean) -> Unit
    ) : RecyclerView.Adapter<AppsAdapter.ViewHolder>() {

        class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            val ivIcon: ImageView = view.findViewById(R.id.ivAppIcon)
            val tvName: TextView = view.findViewById(R.id.tvAppName)
            val tvPkg: TextView = view.findViewById(R.id.tvPackageName)
            val tvStatus: TextView = view.findViewById(R.id.tvStatusBadge)
            val switchRestrict: SwitchCompat = view.findViewById(R.id.switchRestrict)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
            val view = LayoutInflater.from(parent.context).inflate(R.layout.item_app, parent, false)
            return ViewHolder(view)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val item = items[position]
            holder.ivIcon.setImageDrawable(item.icon)
            holder.tvName.text = if (item.isProtected) "${item.name} [Защищено]" else item.name
            holder.tvPkg.text = item.packageName

            if (item.isRestricted) {
                holder.tvStatus.text = "● Ограничено"
                holder.tvStatus.setTextColor(Color.parseColor("#2E7D32"))
            } else {
                holder.tvStatus.text = "● Неограничено"
                holder.tvStatus.setTextColor(Color.parseColor("#E65100"))
            }

            holder.switchRestrict.setOnCheckedChangeListener(null)
            holder.switchRestrict.isChecked = item.isRestricted
            holder.switchRestrict.setOnCheckedChangeListener { _, isChecked ->
                onToggleRestrict(item, isChecked)
            }

            holder.itemView.setOnClickListener {
                onAppClick(item)
            }
        }
    }
}
