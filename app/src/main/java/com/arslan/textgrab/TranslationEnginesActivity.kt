package com.arslan.textgrab

import android.os.Bundle
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.view.HapticFeedbackConstants
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.arslan.textgrab.databinding.ActivityEnginesBinding
import com.arslan.textgrab.databinding.ItemEngineBinding
import com.google.android.material.chip.Chip
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class TranslationEnginesActivity : AppCompatActivity() {
    private lateinit var binding: ActivityEnginesBinding
    private val cards = LinkedHashMap<String, ItemEngineBinding>()
    private var expanded: String? = null
    private var testJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        binding = ActivityEnginesBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbar.setNavigationOnClickListener { finish() }
        ViewCompat.setOnApplyWindowInsetsListener(binding.scroll) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.updatePadding(left = bars.left, right = bars.right, bottom = bars.bottom)
            insets
        }
        for (info in EngineSettings.engines) {
            val card = ItemEngineBinding.inflate(layoutInflater, binding.engineList, true)
            cards[info.id] = card
            bind(info, card)
        }
        refresh()
    }

    private fun bind(info: EngineSettings.Info, card: ItemEngineBinding) {
        card.engineName.setText(info.title)
        card.engineSummary.setText(info.summary)
        card.engineExpand.isVisible = info.isCloud
        card.engineExpand.setOnClickListener { toggle(info.id) }
        card.engineHeader.setOnClickListener {
            if (EngineSettings.isReady(this, info.id)) {
                it.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
                EngineSettings.select(this, info.id)
                refresh()
            } else {
                toggle(info.id)
            }
        }
        if (!info.isCloud) return

        val c = card.config
        val config = EngineSettings.config(this, info.id)
        c.configHelp.isVisible = info.keyHelp != 0
        if (info.keyHelp != 0) c.configHelp.setText(info.keyHelp)
        c.modelLayout.isVisible = info.hasModel
        c.endpointLayout.isVisible = info.hasEndpoint
        c.keyInput.setText(config.key)
        c.modelInput.setText(config.model)
        c.endpointInput.setText(config.endpoint)
        c.endpointLayout.placeholderText = info.defaultEndpoint.ifBlank { getString(R.string.engine_endpoint_auto) }
        c.presetScroll.isVisible = info.presets.isNotEmpty()
        for (preset in info.presets) {
            c.presetGroup.addView(Chip(this, null, com.google.android.material.R.attr.chipStyle).apply {
                text = preset.label
                isCheckable = true
                isChecked = preset.endpoint == config.endpoint && preset.model == config.model
                setOnClickListener {
                    c.endpointInput.setText(preset.endpoint)
                    c.modelInput.setText(preset.model)
                }
            })
        }

        fun current() = EngineSettings.Config(
            endpoint = c.endpointInput.text?.toString()?.trim().orEmpty().ifBlank { info.defaultEndpoint },
            model = c.modelInput.text?.toString()?.trim().orEmpty().ifBlank { info.defaultModel },
            key = c.keyInput.text?.toString()?.trim().orEmpty(),
        )

        c.btnTest.setOnClickListener { test(info, current(), card) }
        c.btnSave.setOnClickListener {
            val now = current()
            EngineSettings.saveConfig(this, info.id, now.endpoint, now.model, now.key)
            if (!EngineSettings.isReady(this, info.id)) {
                c.keyLayout.error = getString(R.string.engine_not_configured)
                return@setOnClickListener
            }
            it.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            EngineSettings.select(this, info.id)
            expanded = null
            refresh()
        }
        c.btnClear.setOnClickListener {
            EngineSettings.clear(this, info.id)
            if (EngineSettings.selectedId(this) == info.id) EngineSettings.select(this, EngineSettings.ON_DEVICE)
            c.keyInput.text = null
            c.modelInput.setText(info.defaultModel)
            c.endpointInput.setText(info.defaultEndpoint)
            c.testResult.isVisible = false
            refresh()
        }
    }

    private fun test(info: EngineSettings.Info, config: EngineSettings.Config, card: ItemEngineBinding) {
        val c = card.config
        if (!EngineSettings.isUsable(info, config)) {
            c.keyLayout.error = getString(R.string.engine_not_configured)
            return
        }
        c.keyLayout.error = null
        testJob?.cancel()
        c.btnTest.isEnabled = false
        TransitionManager.beginDelayedTransition(binding.engineList, transition())
        c.testResult.isVisible = true
        c.testResult.setText(R.string.engine_testing)
        testJob = lifecycleScope.launch {
            val result = runCatching {
                engineFor(info.id, config).translate(
                    TranslationRequest(listOf(SAMPLE), listOf("en"), Translator.defaultTarget(this@TranslationEnginesActivity))
                ).firstOrNull().orEmpty()
            }
            c.btnTest.isEnabled = true
            result.onSuccess {
                c.btnTest.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                c.testResult.text = getString(R.string.engine_test_ok, it.trim())
            }.onFailure { e ->
                if (e is CancellationException) throw e
                c.btnTest.performHapticFeedback(HapticFeedbackConstants.REJECT)
                c.testResult.text = getString(R.string.engine_test_failed, e.localizedMessage ?: e.javaClass.simpleName)
            }
        }
    }

    private fun toggle(id: String) {
        expanded = if (expanded == id) null else id
        refresh()
    }

    private fun refresh() {
        TransitionManager.beginDelayedTransition(binding.engineList, transition())
        val selected = EngineSettings.selectedId(this)
        for ((id, card) in cards) {
            val info = EngineSettings.info(id)
            val open = expanded == id
            card.root.isChecked = id == selected
            card.root.strokeWidth = resources.displayMetrics.density.let { if (id == selected) (2 * it).toInt() else it.toInt() }
            card.engineRadio.isChecked = id == selected
            card.engineStatus.setText(
                when {
                    !info.isCloud -> R.string.engine_offline
                    EngineSettings.isReady(this, id) -> R.string.engine_configured
                    else -> R.string.engine_not_configured
                }
            )
            card.config.root.isVisible = open
            card.engineExpand.animate().rotation(if (open) 270f else 90f)
                .setDuration(EXPAND_MS).setInterpolator(SelectableOcrView.EMPHASIZED_DECELERATE)
            if (!open) testJob?.takeIf { it.isActive && expanded == null }?.cancel()
        }
    }

    private fun transition() = AutoTransition().setDuration(EXPAND_MS).setInterpolator(SelectableOcrView.EMPHASIZED_DECELERATE)

    private fun engineFor(id: String, config: EngineSettings.Config): TranslationEngine =
        when (id) {
            EngineSettings.DEEPL -> DeepLEngine(config)
            EngineSettings.GOOGLE -> GoogleTranslateEngine(config)
            EngineSettings.OPENAI -> OpenAiEngine(config)
            EngineSettings.ANTHROPIC -> AnthropicEngine(config)
            else -> MlKitEngine
        }

    private companion object {
        const val SAMPLE = "Settings are saved automatically."
        const val EXPAND_MS = 350L
    }
}
