package app.lumen.player.ui

import android.animation.ValueAnimator
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.doOnPreDraw
import app.lumen.player.R
import app.lumen.player.jellyfin.JfItem
import app.lumen.player.util.Ui

/**
 * Home's rows like Netflix: the row you're on opens. Its title is first and big ([FocusFirstRow]), the
 * rows below move down, and what the title is about fades in in the room that makes. The rows keep
 * their (closed) layout; opening only moves them, together with the page, in one animation.
 */
class NetflixRows(
	private val host: MainActivity,
	private val scroll: TvScrollView,
	private val column: LinearLayout,
) : TvScrollView.FocusRows {

	private class Row(val view: LinearLayout, val cards: FocusFirstRow, val strip: LinearLayout, var items: List<JfItem>, val words: Words, val extra: Int) {
		/** 0 = closed, 1 = open (the rows below are [extra] lower). */
		var open = 0f
	}

	private class Words(val box: LinearLayout, val kind: TextView, val title: TextView, val facts: TextView, val overview: TextView)

	/** The size of a row's cards, and the row itself: see [prepare]. */
	class Prepared internal constructor(val cardSize: Pair<Int, Int>, internal val add: (List<JfItem>) -> Unit)

	private val rows = mutableListOf<Row>()
	private var current: Row? = null
	private var animator: ValueAnimator? = null
	/** Focus came before the first layout: placed (without moving) just before the page is drawn. */
	private var waiting: (() -> Unit)? = null
	private val bottomPadding = column.paddingBottom

	private val pageHeight: Int
		get() = scroll.height.takeIf { it > 0 } ?: host.contentArea.height.takeIf { it > 0 } ?: host.resources.displayMetrics.heightPixels
	private val pageWidth: Int
		get() = scroll.width.takeIf { it > 0 } ?: host.contentArea.width.takeIf { it > 0 } ?: host.resources.displayMetrics.widthPixels

	/** Forgets all rows (the page is built again). */
	fun clear() {
		animator?.cancel()
		animator = null
		waiting = null
		rows.clear()
		current = null
		setBottomRoom(0)
	}

	/** The page ends where the last row's words end (not lower: DOWN there must know it is the end). */
	private fun setBottomRoom(extra: Int) =
		column.setPadding(column.paddingLeft, column.paddingTop, column.paddingRight, maxOf(bottomPadding, extra))

	/**
	 * Gets [rowView] (from [Cards.row] with focusFirst) ready. The cards are as big as you chose, or
	 * smaller when the big one with its words would not fit on the screen. Call add with the items when
	 * the cards are in.
	 */
	fun prepare(rowView: View, strip: LinearLayout, style: CardStyle): Prepared? {
		val view = rowView as? LinearLayout ?: return null
		val cards = strip.parent as? FocusFirstRow ?: return null
		val (wantedW, wantedH) = host.cards.cardSize(style)
		val grow = when (host.prefs.cardZoom) { 0 -> 1.2f; 2 -> 1.5f; else -> 1.35f }
		val pad = Ui.dp(host, 7) // around the picture in item_card
		val gap = Ui.dp(host, 10)
		val end = Ui.dp(host, 18)
		val heading = view.getChildAt(0).let {
			it.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
			it.measuredHeight
		}
		val words = words()
		var lines = 3
		var wordsHeight = measureWords(words, lines)
		fun roomForCard() = pageHeight - Ui.dp(host, TOP_DP) - view.paddingTop - heading - strip.paddingTop - gap - wordsHeight - end
		// A very low screen: rather a shorter description than tiny pictures.
		val least = minOf(wantedH, Ui.dp(host, 110))
		while (lines > 1 && roomForCard() / grow - pad < least) wordsHeight = measureWords(words, --lines)
		val height = minOf(wantedH.toFloat(), roomForCard() / grow - pad).coerceAtLeast(minOf(wantedH, Ui.dp(host, 80)).toFloat()).toInt()
		val width = (height.toFloat() * wantedW / wantedH).toInt()

		cards.grow = grow
		cards.onStart = { if (!host.topNavigation) host.focusMenu() }
		// Room after the last card, so that one can come first too.
		strip.setPadding(strip.paddingLeft, strip.paddingTop, maxOf(strip.paddingRight, pageWidth - width), strip.paddingBottom)

		// The words are drawn below the row, in the room the rows below make: they take no place themselves.
		val closed = height + 2 * pad + strip.paddingBottom
		val below = ((height + pad) * grow).toInt() + gap - closed
		view.addView(words.box, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, wordsHeight).apply {
			marginStart = strip.paddingLeft + pad
			topMargin = below
			bottomMargin = -(below + wordsHeight)
		})
		val extra = (below + wordsHeight + end).coerceAtLeast(0)
		return Prepared(width to height) { items ->
			rows += Row(view, cards, strip, items, words, extra)
			setBottomRoom(extra)
		}
	}

	/** Same rows, fresh watched state and progress. */
	fun update(index: Int, items: List<JfItem>) {
		val row = rows.getOrNull(index) ?: return
		row.items = items
		if (row !== current) return
		val item = itemOf(row, row.cards.last ?: return) ?: return
		write(row.words, item, ShowInfo.cached(item), waiting = false)
	}

	// Focus ------------------------------------------------------------------------------------

	private fun cardOf(row: Row, view: View): View? {
		var v: View? = view
		while (v != null) {
			val parent = v.parent
			if (parent === row.strip) return v
			v = parent as? View
		}
		return null
	}

	private fun itemOf(row: Row, card: View): JfItem? = row.items.getOrNull(row.strip.indexOfChild(card))

	/** UP / DOWN into a row lands on the title you were on there (the first one in view). */
	override fun landing(next: View): View {
		val row = rows.firstOrNull { cardOf(it, next) != null } ?: return next
		if (row === current) return next
		return row.cards.last ?: row.strip.getChildAt(0) ?: next
	}

	override fun onFocus(view: View): Boolean {
		val row = rows.firstOrNull { cardOf(it, view) != null }
		if (rows.isEmpty()) return false
		val card = row?.let { cardOf(it, view) }
		if (rows.last().view.isLaidOut) {
			waiting = null
			show(row, card, host.prefs.animations)
			return true
		}
		val first = waiting == null
		waiting = { show(row, card, animate = false) }
		if (first) scroll.doOnPreDraw {
			val place = waiting
			waiting = null
			place?.invoke()
		}
		return true
	}

	/** Opens [row] with [card] in front (null: none, you're on the banner) and brings it into view. */
	private fun show(row: Row?, card: View?, animate: Boolean) {
		val old = current
		current = row
		if (old != null && old !== row) {
			old.cards.select(null, animate)
			hideWords(old.words, animate)
		}
		if (row != null && card != null) {
			row.cards.select(card, animate)
			showWords(row, card)
		}
		val toY = pageTop(row)
		// Sideways in the same row: the page is there, or on its way.
		if (row === old && (scroll.scrollY == toY || animator?.isRunning == true)) return
		rows.forEach {
			// (the rows may still be rising in after loading)
			it.view.animate().cancel()
			it.view.alpha = 1f
		}
		val from = FloatArray(rows.size) { rows[it].open }
		val fromY = scroll.scrollY
		animator?.cancel()
		if (!animate) {
			step(from, row, fromY, toY, 1f)
			return
		}
		animator = ValueAnimator.ofFloat(0f, 1f).apply {
			duration = Shine.ms(320L)
			interpolator = DecelerateInterpolator(1.7f)
			addUpdateListener { step(from, row, fromY, toY, it.animatedValue as Float) }
			start()
		}
	}

	private fun step(from: FloatArray, target: Row?, fromY: Int, toY: Int, t: Float) {
		var shift = 0f
		for (i in 0 until minOf(from.size, rows.size)) {
			val row = rows[i]
			row.open = from[i] + ((if (row === target) 1f else 0f) - from[i]) * t
			if (row.view.translationY != shift) row.view.translationY = shift
			shift += row.extra * row.open
		}
		scroll.scrollTo(0, fromY + ((toY - fromY) * t).toInt())
	}

	/** Where the page is when [row] is open: the very top if it all fits there, else the row's heading on top. */
	private fun pageTop(row: Row?): Int {
		if (row == null) return 0
		val top = row.view.top
		if (top + row.view.height + row.extra <= scroll.height) return 0
		return (top - Ui.dp(host, TOP_DP)).coerceIn(0, maxOf(0, column.height - scroll.height))
	}

	// Words ------------------------------------------------------------------------------------

	private fun words(): Words {
		fun line(sizeSp: Float, colorAttr: Int, above: Int) = TextView(host).apply {
			maxLines = 1
			ellipsize = TextUtils.TruncateAt.END
			setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
			setTextColor(Ui.color(host, colorAttr))
			setPadding(0, Ui.dp(host, above), 0, 0)
		}
		val kind = line(11f, R.attr.lumenAccent, 0).apply {
			typeface = Ui.bold(host)
			letterSpacing = 0.18f
		}
		val title = line(25f, R.attr.lumenText, 1).apply { typeface = Ui.display(host) }
		val facts = line(13.5f, R.attr.lumenText2, 3).apply { typeface = Ui.bold(host) }
		val overview = line(15f, R.attr.lumenText, 7).apply { setLineSpacing(0f, 1.15f) }
		val box = LinearLayout(host).apply {
			orientation = LinearLayout.VERTICAL
			visibility = View.INVISIBLE
		}
		listOf(kind, title, facts).forEach {
			box.addView(it, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
		}
		box.addView(overview, LinearLayout.LayoutParams(minOf((pageWidth * 0.66f).toInt(), Ui.dp(host, 680)), ViewGroup.LayoutParams.WRAP_CONTENT))
		return Words(box, kind, title, facts, overview)
	}

	/** The words' height with a description of [lines] lines; it is the same for every title. */
	private fun measureWords(words: Words, lines: Int): Int {
		words.overview.setLines(lines)
		words.overview.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
		listOf(words.kind, words.title, words.facts, words.overview).forEach { it.text = "Åg ★ 8" }
		words.box.measure(
			View.MeasureSpec.makeMeasureSpec(pageWidth, View.MeasureSpec.EXACTLY),
			View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
		)
		// A fixed height: a shorter or longer description never lays the page out again.
		words.overview.layoutParams.height = words.overview.measuredHeight
		return words.box.measuredHeight
	}

	private fun write(words: Words, item: JfItem, show: JfItem?, waiting: Boolean) {
		words.kind.text = FeatureText.kind(item, show)
		words.title.text = FeatureText.title(item, show)
		words.facts.text = FeatureText.facts(host, item, show)
		words.overview.text = if (waiting) "" else FeatureText.overview(item, show).orEmpty()
	}

	private fun showWords(row: Row, card: View) {
		val item = itemOf(row, card) ?: return
		val words = row.words
		val show = ShowInfo.cached(item)
		val needed = show == null && ShowInfo.needsShow(item)
		write(words, item, show, waiting = needed)
		words.overview.animate().cancel()
		words.overview.alpha = OVERVIEW_ALPHA
		words.box.animate().cancel()
		words.box.visibility = View.VISIBLE
		if (host.prefs.animations) {
			words.box.alpha = 0f
			words.box.translationY = Ui.dp(host, 10).toFloat()
			words.box.animate().alpha(1f).translationY(0f).setStartDelay(Shine.ms(110L)).setDuration(Shine.ms(340L))
				.setInterpolator(DecelerateInterpolator(1.6f)).withEndAction(null).start()
		} else {
			words.box.alpha = 1f
			words.box.translationY = 0f
		}
		if (needed) ShowInfo.load(host, item) { loaded ->
			if (current !== row || row.cards.last !== card) return@load
			write(words, item, loaded, waiting = false)
			words.overview.alpha = 0f
			words.overview.animate().alpha(OVERVIEW_ALPHA).setDuration(260L).start()
		}
	}

	private fun hideWords(words: Words, animate: Boolean) {
		words.box.animate().cancel()
		if (!animate) {
			words.box.visibility = View.INVISIBLE
			return
		}
		words.box.animate().alpha(0f).translationY(0f).setStartDelay(0L).setDuration(Shine.ms(120L))
			.withEndAction { words.box.visibility = View.INVISIBLE }.start()
	}

	private companion object {
		/** Room above an open row's heading (the row has its own room there too). */
		const val TOP_DP = 4
		const val OVERVIEW_ALPHA = 0.88f
	}
}
