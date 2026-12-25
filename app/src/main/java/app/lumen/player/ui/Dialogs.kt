package app.lumen.player.ui

import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.content.ContextCompat
import app.lumen.player.R
import app.lumen.player.util.Ui

/** Simple TV-friendly text input and confirmation dialogs. */
object Dialogs {
	fun input(
		context: Context,
		title: String,
		initial: String?,
		hint: String = "",
		password: Boolean = false,
		onOk: (String) -> Unit,
	) {
		val field = EditText(context).apply {
			setText(initial.orEmpty())
			this.hint = hint
			setSingleLine()
			inputType = if (password) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
			else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
			setTextColor(Ui.color(context, R.attr.lumenText))
			setHintTextColor(Ui.color(context, R.attr.lumenText3))
			background = ContextCompat.getDrawable(context, R.drawable.bg_edit)
			val pad = Ui.dp(context, 16)
			setPadding(pad, pad, pad, pad)
			setSelection(text.length)
		}
		val container = FrameLayout(context).apply {
			val pad = Ui.dp(context, 24)
			setPadding(pad, Ui.dp(context, 8), pad, 0)
			addView(field)
		}
		AlertDialog.Builder(context)
			.setTitle(title)
			.setView(container)
			.setPositiveButton("Save") { _, _ -> onOk(field.text.toString().trim()) }
			.setNegativeButton("Cancel", null)
			.show()
		field.requestFocus()
	}

	/**
	 * What cards do when you come to them, in a panel at the side. Every choice counts at once and is played on [card], the one
	 * that was held: the panel stays open and leaves it in sight. BACK closes.
	 */
	fun animations(activity: BaseActivity, card: View) {
		val prefs = activity.prefs
		val dialog = Dialog(activity)
		dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
		val list = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
		val b = PanelBuilder(list, compact = true)
		val rows = mutableListOf<View>()
		fun marks() = rows.forEachIndexed { i, row ->
			val chosen = if (prefs.animations) i == prefs.animStyle.coerceIn(Shine.STYLES.indices) else i == rows.lastIndex
			row.findViewById<View>(R.id.row_check).visibility = if (chosen) View.VISIBLE else View.INVISIBLE
		}
		fun play() {
			activity.applyAnimations()
			// (the page may have been filled again behind the panel)
			if (card.isAttachedToWindow) Shine.show(card, Ui.color(activity, R.attr.lumenAccent))
		}
		b.header("Animation")
		Shine.STYLES.forEachIndexed { i, style ->
			rows += b.option(style.name, style.about, selected = false) {
				prefs.animations = true
				prefs.animStyle = i
				marks()
				play()
			}
		}
		b.stepper("Speed", value = { Shine.SPEEDS[prefs.animSpeed.coerceIn(Shine.SPEEDS.indices)] }) { d, _ ->
			prefs.animSpeed = (prefs.animSpeed.coerceIn(Shine.SPEEDS.indices) + d + Shine.SPEEDS.size) % Shine.SPEEDS.size
			play()
		}
		rows += b.option("Off", "Cards only grow; pages and rows don't move either", selected = false) {
			prefs.animations = false
			marks()
			play()
		}
		marks()
		val scroll = ScrollView(activity).apply {
			isVerticalScrollBarEnabled = false
			val pad = Ui.dp(activity, 14)
			setPadding(pad, pad, pad, pad)
			addView(list)
		}
		dialog.setContentView(scroll)
		dialog.window?.apply {
			// On the other side of the screen than the card, and hardly darker behind.
			val at = IntArray(2).also { card.getLocationOnScreen(it) }
			val screen = activity.resources.displayMetrics
			val right = at[0] + card.width / 2 < screen.widthPixels / 2
			setBackgroundDrawable(ContextCompat.getDrawable(activity, R.drawable.bg_hud))
			setGravity(Gravity.CENTER_VERTICAL or (if (right) Gravity.END else Gravity.START))
			setLayout(Ui.dp(activity, 330), WindowManager.LayoutParams.WRAP_CONTENT)
			attributes = attributes.apply { x = Ui.dp(activity, 24) }
			setDimAmount(0.2f)
		}
		dialog.show()
		(rows.getOrNull(if (prefs.animations) prefs.animStyle.coerceIn(Shine.STYLES.indices) else rows.lastIndex) ?: b.initialFocus())?.requestFocus()
	}

	fun confirm(context: Context, title: String, message: String, ok: String, onOk: () -> Unit) {
		AlertDialog.Builder(context)
			.setTitle(title)
			.setMessage(message)
			.setPositiveButton(ok) { _, _ -> onOk() }
			.setNegativeButton("Cancel", null)
			.show()
	}
}
