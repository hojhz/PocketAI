package com.pocketmoe.app

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import com.pocketmoe.app.ui.BenchmarkFragment
import com.pocketmoe.app.ui.COLOR_BG
import com.pocketmoe.app.ui.COLOR_BORDER
import com.pocketmoe.app.ui.COLOR_MUTED
import com.pocketmoe.app.ui.COLOR_PRIMARY
import com.pocketmoe.app.ui.COLOR_PRIMARY_SOFT
import com.pocketmoe.app.ui.COLOR_SURFACE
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
import java.util.EnumMap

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
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(KEY_DESTINATION, activeDestination?.name)
        super.onSaveInstanceState(outState)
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
