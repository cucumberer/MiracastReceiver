package top.jast.miracastreceiver.ui

import android.app.Dialog
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.DialogFragment
import top.jast.miracastreceiver.R
import top.jast.miracastreceiver.castplus.CastPlusReceiver
import top.jast.miracastreceiver.castplus.CastPlusVideoCapabilities
import top.jast.miracastreceiver.castplus.CastPlusVideoSettings
import top.jast.miracastreceiver.databinding.DialogCastplusVideoBinding
import top.jast.miracastreceiver.util.AppSettings

/** Stage all changes together. Back or Cancel leaves the receiver untouched. */
class CastPlusVideoDialog : DialogFragment() {
    private lateinit var draft: CastPlusVideoSettings
    private var picker: AlertDialog? = null

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val context = requireContext()
        val views = DialogCastplusVideoBinding.inflate(layoutInflater)
        val capabilities = CastPlusVideoCapabilities(context)
        draft = if (savedInstanceState == null) AppSettings.castPlusVideo(context) else
            CastPlusVideoSettings.fromStored(savedInstanceState.getInt("resolution"),
                savedInstanceState.getInt("fps"), savedInstanceState.getInt("mbps"),
                savedInstanceState.getBoolean("stats"))

        val auto = getString(R.string.quality_auto)
        fun resolution(value: Int) = when (value) {
            0 -> auto
            2160 -> getString(R.string.castplus_4k)
            else -> "${value}p"
        }
        fun fps(value: Int) = if (value == 60) getString(R.string.castplus_60) else "$value FPS"
        fun bitrate(value: Int) = if (value == 0) auto else "$value Mbps"
        fun label(title: Int, value: String) = getString(R.string.castplus_option, getString(title), value)
        fun render() {
            val profile = capabilities.profile(draft)
            views.preview.text = getString(R.string.castplus_preview, profile.description)
            views.resolution.text = label(R.string.castplus_resolution, resolution(draft.resolution))
            views.frameRate.text = label(R.string.info_frame_rate, fps(draft.fps))
            views.bitrate.text = label(R.string.castplus_bitrate, bitrate(draft.bitrateMbps))
            views.stats.text = label(R.string.castplus_stats,
                getString(if (draft.showStats) R.string.castplus_on_start else R.string.castplus_on_demand))
            views.hint.text = buildString {
                if (draft.fps != profile.fps) appendLine(getString(R.string.castplus_limited))
                append(getString(R.string.castplus_hint))
            }
        }
        fun choose(title: Int, options: List<Int>, current: Int, format: (Int) -> String, set: (Int) -> Unit) {
            picker = AlertDialog.Builder(context).setTitle(title)
                .setSingleChoiceItems(options.map(format).toTypedArray(), options.indexOf(current)) { dialog, index ->
                    set(options[index])
                    render()
                    dialog.dismiss()
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
        }
        views.resolution.setOnClickListener {
            choose(R.string.castplus_resolution, CastPlusVideoSettings.resolutions, draft.resolution, ::resolution) {
                draft = draft.copy(resolution = it)
            }
        }
        views.frameRate.setOnClickListener {
            choose(R.string.info_frame_rate, CastPlusVideoSettings.rates, draft.fps, ::fps) {
                draft = draft.copy(fps = it)
            }
        }
        views.bitrate.setOnClickListener {
            choose(R.string.castplus_bitrate, CastPlusVideoSettings.bitrates, draft.bitrateMbps, ::bitrate) {
                draft = draft.copy(bitrateMbps = it)
            }
        }
        views.stats.setOnClickListener {
            draft = draft.copy(showStats = !draft.showStats)
            render()
        }
        render()
        return AlertDialog.Builder(context).setTitle(R.string.castplus_video).setView(views.root)
            .setNeutralButton(R.string.castplus_defaults, null)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.castplus_save) { _, _ ->
                AppSettings.setCastPlusVideo(context, draft)
                // Binding and disconnection already read preferences. Never restart a live session.
                val receiver = CastPlusReceiver.current
                val failed = receiver != null && receiver.state.value.status == CastPlusReceiver.Status.READY &&
                    !receiver.updateVideoCapability()
                Toast.makeText(context, if (failed) R.string.castplus_save_failed else R.string.castplus_saved,
                    Toast.LENGTH_LONG).show()
            }.create().apply {
                setOnShowListener {
                    getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                        draft = CastPlusVideoSettings()
                        render()
                        views.resolution.requestFocus()
                    }
                    views.resolution.requestFocus()
                }
            }
    }

    override fun onStart() {
        super.onStart()
        val metrics = resources.displayMetrics
        dialog?.window?.setLayout(minOf((520 * metrics.density).toInt(), metrics.widthPixels),
            ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("resolution", draft.resolution)
        outState.putInt("fps", draft.fps)
        outState.putInt("mbps", draft.bitrateMbps)
        outState.putBoolean("stats", draft.showStats)
    }

    override fun onDestroyView() {
        picker?.dismiss()
        picker = null
        super.onDestroyView()
    }
}
