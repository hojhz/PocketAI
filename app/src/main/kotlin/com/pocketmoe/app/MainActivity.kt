package com.pocketmoe.app

import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.pocketmoe.app.core.update.UpdateInfo
import com.pocketmoe.app.ui.BenchmarkFragment
import com.pocketmoe.app.ui.COLOR_BG
import com.pocketmoe.app.ui.COLOR_BORDER
import com.pocketmoe.app.ui.COLOR_ERROR
import com.pocketmoe.app.ui.COLOR_MUTED
import com.pocketmoe.app.ui.COLOR_PRIMARY
import com.pocketmoe.app.ui.COLOR_PRIMARY_SOFT
import com.pocketmoe.app.ui.COLOR_SURFACE
import com.pocketmoe.app.ui.COLOR_TEXT
import com.pocketmoe.app.ui.ChatFragment
import com.pocketmoe.app.ui.DeviceFragment
import com.pocketmoe.app.ui.BackupFragment
import com.pocketmoe.app.ui.KnowledgeFragment
import com.pocketmoe.app.ui.ModelsFragment
import com.pocketmoe.app.ui.PresetFragment
import com.pocketmoe.app.ui.SettingsFragment
import com.pocketmoe.app.ui.TtsFragment
import com.pocketmoe.app.ui.dp
import com.pocketmoe.app.ui.dpF
import com.pocketmoe.app.ui.roundedDrawable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.io.File
import java.util.EnumMap
import java.util.Locale

class MainActivity : AppCompatActivity() {
    private enum class Destination {
        CHAT,
        MODELS,
        DEVICE,
        BENCHMARK,
        SETTINGS,
        TTS,
        KNOWLEDGE,
        PRESETS,
        BACKUP,
    }

    private data class NavItem(
        val label: String,
        val iconRes: Int,
        val destination: Destination,
    )

    private class TabBinding(
        val item: LinearLayout,
        val icon: ImageView,
        val label: TextView,
    )

    private lateinit var content: FrameLayout
    private lateinit var navigationDock: LinearLayout
    private val tabBindings = EnumMap<Destination, TabBinding>(Destination::class.java)
    private var activeDestination: Destination? = null
    private var updateDialog: AlertDialog? = null
    private var updateDownloadJob: Job? = null
    private var pendingUpdate: UpdateInfo? = null

    private val navItems = listOf(
        NavItem("对话", R.drawable.ic_nav_chat, Destination.CHAT),
        NavItem("模型", R.drawable.ic_nav_models, Destination.MODELS),
        NavItem("设备", R.drawable.ic_nav_device, Destination.DEVICE),
        NavItem("基准", R.drawable.ic_nav_benchmark, Destination.BENCHMARK),
        NavItem("设置", R.drawable.ic_nav_settings, Destination.SETTINGS),
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        supportFragmentManager.setFragmentResultListener(NAVIGATION_RESULT, this) { _, result ->
            when (result.getString("target")) {
                "chat" -> showDestination(Destination.CHAT, force = true)
                "tts" -> showDestination(Destination.TTS, force = true)
                "models" -> showDestination(Destination.MODELS, force = true)
                "knowledge" -> showDestination(Destination.KNOWLEDGE, force = true)
                "presets" -> showDestination(Destination.PRESETS, force = true)
                "backup" -> showDestination(Destination.BACKUP, force = true)
            }
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
        }

        content = FrameLayout(this).apply {
            id = View.generateViewId()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        root.addView(content)

        navigationDock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(6), dp(6), dp(6))
            background = roundedDrawable(COLOR_SURFACE, 27f, COLOR_BORDER)
            elevation = dpF(2.5f)
            clipToOutline = true
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(68),
            ).apply {
                leftMargin = dp(12)
                rightMargin = dp(12)
                bottomMargin = dp(8)
            }
        }
        for (item in navItems) {
            val binding = createNavigationItem(item)
            navigationDock.addView(
                binding.item,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f),
            )
            tabBindings[item.destination] = binding
        }
        root.addView(navigationDock)
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(
                bars.left,
                bars.top,
                bars.right,
                maxOf(bars.bottom, ime.bottom),
            )
            navigationDock.visibility =
                if (insets.isVisible(WindowInsetsCompat.Type.ime())) View.GONE else View.VISIBLE
            insets
        }
        ViewCompat.requestApplyInsets(root)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    activeDestination == Destination.TTS ->
                        showDestination(Destination.CHAT, force = true)
                    activeDestination == Destination.KNOWLEDGE ||
                        activeDestination == Destination.PRESETS ||
                        activeDestination == Destination.BACKUP ->
                        showDestination(Destination.SETTINGS, force = true)
                    activeDestination != null && activeDestination != Destination.CHAT ->
                        showDestination(Destination.CHAT, force = true)
                    else -> {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })

        showDestination(
            Destination.entries.firstOrNull {
                it.name == savedInstanceState?.getString(KEY_DESTINATION)
            } ?: Destination.CHAT,
            force = true,
        )
        if (savedInstanceState == null) checkForAppUpdate()
    }

    override fun onResume() {
        super.onResume()
        val pending = pendingUpdate ?: return
        if (isFinishing || isDestroyed) return
        pendingUpdate = null
        if (canRequestPackageInstalls()) {
            showUpdateDialog(pending, autoStart = true)
        } else {
            Toast.makeText(this, "未授予安装未知应用权限，已取消更新", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        updateDownloadJob?.cancel()
        updateDownloadJob = null
        updateDialog?.dismiss()
        updateDialog = null
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(KEY_DESTINATION, activeDestination?.name)
        super.onSaveInstanceState(outState)
    }

    // ---------------------------------------------------------------- updates

    private fun checkForAppUpdate() {
        lifecycleScope.launch {
            val info = appContainer.updateManager.checkForUpdate(BuildConfig.VERSION_NAME)
            if (info != null && !isFinishing && !isDestroyed) showUpdateDialog(info)
        }
    }

    private fun canRequestPackageInstalls(): Boolean = packageManager.canRequestPackageInstalls()

    private fun openInstallPermissionSettings() {
        try {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName"),
                ),
            )
            Toast.makeText(this, "请允许 PocketAI 安装应用，返回后继续更新", Toast.LENGTH_LONG).show()
        } catch (t: Throwable) {
            pendingUpdate = null
            Toast.makeText(
                this,
                "无法打开安装权限设置：${t.message ?: t.javaClass.simpleName}",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun showUpdateDialog(info: UpdateInfo, autoStart: Boolean = false) {
        if (isFinishing || isDestroyed) return
        updateDialog?.dismiss()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(8), dp(22), dp(4))
        }
        container.addView(TextView(this).apply {
            text = "当前版本 ${BuildConfig.VERSION_NAME} → 新版本 ${info.version}"
            textSize = 13f
            setTextColor(COLOR_TEXT)
        })
        val notes = info.notes.trim().ifBlank { "包含功能改进与问题修复。" }
        val shownNotes = if (notes.length > 3000) {
            notes.take(3000) + "\n…（仅显示前 3000 字，完整内容见 GitHub Release）"
        } else {
            notes
        }
        val notesView = TextView(this).apply {
            text = shownNotes
            textSize = 12.5f
            setTextColor(COLOR_TEXT)
            setLineSpacing(0f, 1.15f)
            setTextIsSelectable(true)
            setPadding(0, dp(8), 0, dp(4))
        }
        container.addView(ScrollView(this).apply {
            addView(notesView)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(220),
            )
        })
        val status = TextView(this).apply {
            text = "更新包 ${formatUpdateBytes(info.apkSize)} · 下载后校验 SHA-256，再调用系统安装器。"
            textSize = 11f
            setTextColor(COLOR_MUTED)
            setPadding(0, dp(4), 0, dp(6))
        }
        container.addView(status)
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(8),
            )
        }
        container.addView(progress)
        val dialog = AlertDialog.Builder(this)
            .setTitle("发现新版本 v${info.version}")
            .setView(container)
            .setPositiveButton("下载并安装", null)
            .setNegativeButton("稍后", null)
            .create()
        dialog.setOnShowListener {
            val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val negative = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            negative.setOnClickListener {
                if (updateDownloadJob?.isActive == true) {
                    updateDownloadJob?.cancel()
                    updateDownloadJob = null
                }
                dialog.dismiss()
            }
            positive.setOnClickListener {
                if (updateDownloadJob?.isActive == true) return@setOnClickListener
                if (!canRequestPackageInstalls()) {
                    pendingUpdate = info
                    dialog.dismiss()
                    openInstallPermissionSettings()
                    return@setOnClickListener
                }
                startUpdateDownload(info, dialog, progress, status, positive)
            }
            if (autoStart) positive.performClick()
        }
        dialog.setOnDismissListener {
            if (updateDialog === dialog) updateDialog = null
        }
        updateDialog = dialog
        dialog.show()
    }

    private fun startUpdateDownload(
        info: UpdateInfo,
        dialog: AlertDialog,
        progress: ProgressBar,
        status: TextView,
        positive: android.widget.Button,
    ) {
        dialog.setCancelable(false)
        progress.visibility = View.VISIBLE
        progress.progress = 0
        status.setTextColor(COLOR_MUTED)
        status.text = "正在准备下载…"
        positive.isEnabled = false
        positive.text = "下载中…"
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE).text = "取消下载"
        updateDownloadJob?.cancel()
        updateDownloadJob = lifecycleScope.launch {
            val result = runCatching {
                appContainer.updateManager.download(info) { downloaded, total ->
                    val percent = if (total > 0L) {
                        ((downloaded * 100L) / total).coerceIn(0L, 100L).toInt()
                    } else {
                        -1
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        if (percent >= 0) progress.progress = percent
                        status.text = if (total > 0L && percent >= 0) {
                            "正在下载 ${percent}% · ${formatUpdateBytes(downloaded)} / ${formatUpdateBytes(total)}"
                        } else {
                            "正在下载 ${formatUpdateBytes(downloaded)}"
                        }
                    }
                }
            }
            val error = result.exceptionOrNull()
            if (error is CancellationException) return@launch
            if (result.isSuccess) {
                progress.progress = 100
                status.setTextColor(COLOR_PRIMARY)
                status.text = "下载完成，校验通过，正在打开系统安装器…"
                val file = result.getOrThrow()
                if (!isFinishing && !isDestroyed) {
                    dialog.dismiss()
                    installUpdateApk(file)
                }
            } else {
                dialog.setCancelable(true)
                progress.visibility = View.GONE
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).text = "稍后"
                positive.isEnabled = true
                positive.text = "重试下载"
                status.setTextColor(COLOR_ERROR)
                status.text = "更新失败：${error?.message ?: "未知错误"}"
            }
        }
    }

    private fun installUpdateApk(file: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                clipData = ClipData.newRawUri("apk", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
            Toast.makeText(this, "已打开系统安装器，请确认安装", Toast.LENGTH_LONG).show()
        } catch (t: Throwable) {
            Toast.makeText(
                this,
                "无法打开安装器：${t.message ?: t.javaClass.simpleName}",
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    private fun formatUpdateBytes(bytes: Long): String = when {
        bytes <= 0L -> "大小未知"
        bytes >= 1024L * 1024L -> "%.1f MB".format(Locale.US, bytes / (1024.0 * 1024.0))
        else -> "%.0f KB".format(Locale.US, bytes / 1024.0)
    }

    private fun createNavigationItem(item: NavItem): TabBinding {
        val tab = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            contentDescription = item.label
            setOnClickListener { showDestination(item.destination) }
        }
        val icon = ImageView(this).apply {
            setImageResource(item.iconRes)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(3), dp(3), dp(3), dp(3))
            layoutParams = LinearLayout.LayoutParams(dp(27), dp(27))
        }
        val label = TextView(this).apply {
            text = item.label
            textSize = 10f
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(0, dp(3), 0, 0)
        }
        tab.addView(icon)
        tab.addView(label)
        return TabBinding(tab, icon, label)
    }

    private fun showDestination(destination: Destination, force: Boolean = false) {
        if (!force && activeDestination == destination) return
        val fragment: Fragment = when (destination) {
            Destination.CHAT -> ChatFragment()
            Destination.MODELS -> ModelsFragment()
            Destination.DEVICE -> DeviceFragment()
            Destination.BENCHMARK -> BenchmarkFragment()
            Destination.SETTINGS -> SettingsFragment()
            Destination.TTS -> TtsFragment()
            Destination.KNOWLEDGE -> KnowledgeFragment()
            Destination.PRESETS -> PresetFragment()
            Destination.BACKUP -> BackupFragment()
        }
        activeDestination = destination
        supportFragmentManager.beginTransaction()
            .setReorderingAllowed(true)
            .replace(content.id, fragment, destination.name)
            .commit()
        updateNavigationSelection(destination)
    }

    private fun updateNavigationSelection(destination: Destination) {
        val selectedDestination = when (destination) {
            Destination.TTS -> Destination.CHAT
            Destination.KNOWLEDGE, Destination.PRESETS, Destination.BACKUP -> Destination.SETTINGS
            else -> destination
        }
        for ((itemDestination, binding) in tabBindings) {
            val selected = itemDestination == selectedDestination
            binding.item.background = if (selected) {
                roundedDrawable(COLOR_PRIMARY_SOFT, 18f)
            } else {
                null
            }
            binding.item.isSelected = selected
            val label = navItems.first { it.destination == itemDestination }.label
            binding.item.contentDescription = if (selected) "$label，已选中" else label
            binding.icon.setColorFilter(if (selected) COLOR_PRIMARY else COLOR_MUTED)
            binding.label.setTextColor(if (selected) COLOR_PRIMARY else COLOR_MUTED)
            binding.icon.alpha = if (selected) 1f else 0.82f
            binding.label.alpha = if (selected) 1f else 0.82f
        }
    }

    companion object {
        const val NAVIGATION_RESULT = "pocketmoe.navigation"
        private const val KEY_DESTINATION = "destination"
    }
}
