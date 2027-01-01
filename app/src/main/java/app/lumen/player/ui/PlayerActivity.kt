package app.lumen.player.ui

import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Typeface
import android.net.Uri
import android.os.SystemClock
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import android.util.TypedValue
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import app.lumen.player.ExternalSubtitle
import app.lumen.player.IntentParser
import app.lumen.player.PlayRequest
import app.lumen.player.R
import app.lumen.player.engine.EngineListener
import app.lumen.player.engine.ExoEngine
import app.lumen.player.engine.PlayerEngine
import app.lumen.player.engine.PlayerMode
import app.lumen.player.engine.ScaleMode
import app.lumen.player.engine.VlcEngine
import app.lumen.player.jellyfin.ItemMetadata
import app.lumen.player.jellyfin.JellyfinApi
import app.lumen.player.jellyfin.Segment
import app.lumen.player.jellyfin.Session
import app.lumen.player.phone.PhoneLink
import app.lumen.player.util.DisplayModeHelper
import app.lumen.player.util.Formatters
import app.lumen.player.util.Images
import app.lumen.player.util.Ui
import app.lumen.player.util.Prefs
import app.lumen.player.util.Reports
import app.lumen.player.util.Skips
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.util.Date
import kotlin.math.roundToInt

class PlayerActivity : ComponentActivity(), EngineListener, TimelineView.Listener, PhoneLink.Player {

	companion object {
		private const val EXTRA_ITEM_ID = "lolish.item_id"
		private const val EXTRA_START_MS = "lolish.start_ms"
		private const val EXTRA_MODE = "lolish.mode"
		private const val EXTRA_LIVE_INDEX = "lolish.live_index"
		private const val EXTRA_FILE_INDEX = "lolish.file_index"
		private const val EXTRA_FILE_RESUME = "lolish.file_resume"
		private const val EXTRA_FILE_VLC = "lolish.file_vlc"
		/** Live TV: a stream with no picture (or sound) this long makes way for the channel's next one. */
		private const val LIVE_NO_PICTURE_MS = 12_000L
		/** Credits that are skipped "by themselves" give you this long to say no. */
		private const val CREDITS_COUNTDOWN_MS = 6_000L
		private val SPEEDS = listOf(0.5f, 0.75f, 0.9f, 1f, 1.1f, 1.25f, 1.5f, 1.75f, 2f)
		/** "Track 3", "Undefined", "External 1"… names that say nothing about the language. */
		private val GENERIC_TRACK = Regex("(?i)(track|spår|stream|external|subtitle|audio)?\\s*\\d*|undefined|unknown|und|disable")
		/** VLC: "Track 2 - [Swedish]". */
		private val VLC_LANGUAGE = Regex("\\[([^\\]]+)]\\s*$")
		/** Subtitles that are not the whole film: signs and songs, or somebody talking about it. */
		private val NOT_ALL = Regex("(?i)forced|signs|songs|comment|karaoke")
		private val SDH = Regex("(?i)\\b(sdh|cc|hi)\\b")
		/** libVLC's own names: "Track 3", "Track 3 - [und]". */
		private val GENERIC_VLC = Regex("(?i)(track|spår)\\s*\\d+(\\s*-\\s*\\[(und|unknown|undefined)?])?")
		private val SUBTITLE_STYLES = listOf("Outline", "Drop shadow", "Background box")
		/** For the phone: the subtitles that Li'Server translates. */
		private const val TRANSLATED = "translated"
		private val SUBTITLE_INDEX = Regex("/Subtitles/(\\d+)/", RegexOption.IGNORE_CASE)

		/** Plays a Jellyfin item inside the app. [startMs] -1 resumes where you left off. */
		/** Live TV: plays channel [index] of [app.lumen.player.livetv.LiveTv.playQueue]; ▲ ▼ / CH+ CH− change channel. */
		fun playLive(context: Context, index: Int) {
			context.startActivity(Intent(context, PlayerActivity::class.java).putExtra(EXTRA_LIVE_INDEX, index))
		}

		/** Files: plays video [index] of [app.lumen.player.files.FileQueue]; Next goes on through that folder. */
		fun playFile(context: Context, index: Int, resume: Boolean, vlc: Boolean) {
			context.startActivity(
				Intent(context, PlayerActivity::class.java)
					.putExtra(EXTRA_FILE_INDEX, index)
					.putExtra(EXTRA_FILE_RESUME, resume)
					.putExtra(EXTRA_FILE_VLC, vlc)
			)
		}

		fun play(context: Context, itemId: String, startMs: Long = -1L, mode: PlayerMode? = null) {
			context.startActivity(
				Intent(context, PlayerActivity::class.java)
					.putExtra(EXTRA_ITEM_ID, itemId)
					.putExtra(EXTRA_START_MS, startMs)
					.putExtra(EXTRA_MODE, mode?.name)
			)
		}
	}

	private enum class EngineKind { EXO, VLC }
	private enum class PanelType { SUBTITLES, AUDIO, SYNC, PLAYER, SETTINGS, CHAPTERS }

	private lateinit var prefs: Prefs
	private lateinit var api: JellyfinApi
	private lateinit var request: PlayRequest

	private var engine: PlayerEngine? = null
	private var engineKind = EngineKind.EXO
	private var metadata: ItemMetadata? = null
	private var session: Session? = null
	private var trickplay: TrickplayLoader? = null
	private var subtitlesForEngine: List<ExternalSubtitle> = emptyList()

	private val handler = Handler(Looper.getMainLooper())
	private val translate: AutoTranslate by lazy { AutoTranslate(this, lifecycleScope, prefs, translateHost) }
	/** The film for which you chose something else than the translation (another subtitle, or none). */
	private var translateOffFor: String? = null
	private var translateRow: View? = null
	private var subtitleDelayMs = 0L
	private var audioDelayMs = 0L
	private var speed = 1f
	private var scaleMode = ScaleMode.AUTO
	private var completed = false
	private var finishing = false
	private var firstFrameShown = false
	private var lastKnownPositionMs = 0L
	private var lastKnownDurationMs = 0L
	private var tickCount = 0
	/** "Last episode – next airs…" is checked once, about a minute before the end. */
	private var lastEpisodeChecked = false
	private var airCard: View? = null

	private var controlsVisible = false
	/** Seeking with LEFT / RIGHT: only the timeline and times show; OK brings up the buttons. */
	private var seekOnly = false
	private var panelType: PanelType? = null
	private var panelReturnFocus: View? = null
	private var scrubbing = false
	private var scrubTargetMs = 0L
	private var activeSegment: Segment? = null
	private val dismissedSegments = mutableSetOf<Segment>()
	/** Skipped by themselves once: going back into one shows the button instead of throwing you out again. */
	private val autoSkipped = mutableSetOf<Segment>()
	private var autoSkipAt = 0L
	/** The intro, the credits, … of this video, from its chapters, Li'Server and Jellyfin (see [Skips]). */
	private var segments: List<Segment> = emptyList()
	private var foundSegments: List<Segment> = emptyList()
	private var skipsJob: kotlinx.coroutines.Job? = null
	private var skipsNote: String? = null

	// In-app playback (launched from the library rather than by another app)
	private var internalItemId: String? = null
	private val isInternal: Boolean get() = internalItemId != null
	private var mode = PlayerMode.EXO_DIRECT
	private val triedModes = mutableSetOf<PlayerMode>()
	private var reporter: PlaybackReporter? = null
	private var lastReportedPaused = false
	private val stutter = StutterMonitor()
	private var firstFrameAt = 0L
	private var stutterSuppressedUntil = 0L
	private var stutterOffForItem = false
	private var lastSeekAt = 0L
	/** True between choosing another player and its first frame: keep the menus out of the way. */
	private var switching = false
	private var rememberCandidate: PlayerMode? = null
	private var goodPlaybackMs = 0L
	private var upNextJob: kotlinx.coroutines.Job? = null
	private var upNextCountdown = 0

	// Views
	private lateinit var root: FrameLayout
	private lateinit var videoContainer: FrameLayout
	private lateinit var loading: View
	private lateinit var loadingTitle: TextView
	private lateinit var buffering: View
	private lateinit var centerIcon: ImageView
	private lateinit var statsView: TextView
	private lateinit var topBar: ViewGroup
	private lateinit var bottomBar: ViewGroup
	private lateinit var titleView: TextView
	private lateinit var subtitleView: TextView
	private lateinit var badges: LinearLayout
	private lateinit var clock: TextView
	private lateinit var endsAt: TextView
	private lateinit var elapsed: TextView
	private lateinit var remaining: TextView
	private lateinit var timeline: TimelineView
	private lateinit var btnPlay: ImageButton
	private lateinit var btnNext: ImageButton
	/** The episode after this one (with a file), for the Next episode button; null when there is none. */
	private var nextEpisodeId: String? = null
	private lateinit var btnChapters: ImageButton
	private lateinit var focusLabel: TextView
	private lateinit var engineLabel: TextView
	private lateinit var preview: View
	private lateinit var previewImage: ImageView
	private lateinit var previewTime: TextView
	private lateinit var previewChapter: TextView
	private lateinit var skipButton: TextView
	private lateinit var toastView: TextView
	private lateinit var panel: ViewGroup
	private lateinit var panelTitle: TextView
	private lateinit var panelScroll: ScrollView
	private lateinit var panelList: LinearLayout
	private lateinit var panelBuilder: PanelBuilder
	private lateinit var errorCard: View
	private lateinit var errorMessage: TextView
	private lateinit var errorActions: LinearLayout
	private lateinit var promptCard: View
	private lateinit var promptTitle: TextView
	private lateinit var promptMessage: TextView
	private lateinit var promptActions: LinearLayout
	private lateinit var promptActions2: LinearLayout
	private lateinit var upNext: View

	private val ticker = object : Runnable {
		override fun run() {
			tick()
			handler.postDelayed(this, 500L)
		}
	}
	private val hideControlsRunnable = Runnable {
		if (engine?.isPlaying == true && panelType == null && !scrubbing) hideControls()
	}
	private val commitScrubRunnable = Runnable { commitScrub() }
	private val hideToastRunnable = Runnable { toastView.animate().alpha(0f).setDuration(250L).start() }

	// Lifecycle -----------------------------------------------------------------------------------

	override fun attachBaseContext(newBase: Context) {
		val scaled = runCatching {
			val scale = Prefs(newBase).textScale.coerceIn(80, 140) / 100f
			if (scale == 1f) return@runCatching newBase
			val config = Configuration(newBase.resources.configuration)
			config.fontScale = config.fontScale * scale
			newBase.createConfigurationContext(config)
		}.getOrDefault(newBase)
		super.attachBaseContext(scaled)
	}

	override fun onCreate(savedInstanceState: Bundle?) {
		app.lumen.player.util.Themes.apply(this, Prefs(this), player = true)
		super.onCreate(savedInstanceState)
		setContentView(R.layout.activity_player)
		prefs = Prefs(this)
		scaleMode = ScaleMode.entries.firstOrNull { it.name == prefs.pictureMode } ?: ScaleMode.AUTO
		api = JellyfinApi(prefs)
		hideSystemUi()
		bindViews()
		Images.init(this)

		onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
			override fun handleOnBackPressed() = handleBack()
		})

		val liveIndex = intent.getIntExtra(EXTRA_LIVE_INDEX, -1)
		if (liveIndex >= 0) {
			val queue = app.lumen.player.livetv.LiveTv.playQueue
			if (queue.isEmpty()) {
				finish()
				return
			}
			liveQueue = queue
			tune(liveIndex, quick = false)
			handler.post(ticker)
			return
		}

		val fileIndex = intent.getIntExtra(EXTRA_FILE_INDEX, -1)
		if (fileIndex >= 0) {
			val queue = app.lumen.player.files.FileQueue.items
			if (fileIndex !in queue.indices) {
				finish()
				return
			}
			fileQueue = queue
			fileForceVlc = intent.getBooleanExtra(EXTRA_FILE_VLC, false)
			startFile(fileIndex, intent.getBooleanExtra(EXTRA_FILE_RESUME, true))
			handler.post(ticker)
			return
		}

		val itemId = intent.getStringExtra(EXTRA_ITEM_ID) ?: app.lumen.player.util.ForHome.itemOf(intent.data)
		if (itemId != null) {
			val current = api.session()
			if (current == null) {
				Toast.makeText(this, "Sign in first", Toast.LENGTH_LONG).show()
				finish()
				return
			}
			session = current
			internalItemId = itemId
			loadingTitle.text = getString(R.string.loading)
			val startMs = intent.getLongExtra(EXTRA_START_MS, -1L)
			val requested = PlayerMode.fromName(intent.getStringExtra(EXTRA_MODE))
			lifecycleScope.launch { startInternal(itemId, startMs, requested) }
			handler.post(ticker)
			return
		}

		val parsed = IntentParser.parse(this, intent)
		if (parsed == null) {
			Toast.makeText(this, "Nothing to play", Toast.LENGTH_LONG).show()
			finish()
			return
		}
		request = parsed
		request.jellyfin?.let { prefs.lastSeenServer = it.baseUrl }
		if (prefs.rememberDelays) {
			val (sub, audio) = prefs.delaysFor(request.itemKey)
			subtitleDelayMs = sub
			audioDelayMs = audio
		}
		titleView.text = request.displayTitle
		loadingTitle.text = request.displayTitle
		updateResult()

		lifecycleScope.launch {
			loadMetadata()
			val kind = if (prefs.engineMode == Prefs.EngineMode.VLC) EngineKind.VLC else EngineKind.EXO
			startEngine(kind, request.startPositionMs)
		}
		handler.post(ticker)
	}

	override fun onWindowFocusChanged(hasFocus: Boolean) {
		super.onWindowFocusChanged(hasFocus)
		if (hasFocus) hideSystemUi()
	}

	override fun onPause() {
		super.onPause()
		if (::request.isInitialized) {
			updateResult()
			saveDelays()
			saveFileResume()
		}
	}

	// Files: videos from this TV or a network share -------------------------------------------------------------

	private var fileQueue: List<app.lumen.player.files.FileItem>? = null
	private var filePos = -1
	private var fileForceVlc = false
	private val isFile: Boolean get() = fileQueue != null

	/** Starts video [pos] of the folder (where you stopped it, unless [resume] is false). */
	private fun startFile(pos: Int, resume: Boolean) {
		val item = fileQueue?.getOrNull(pos) ?: return
		filePos = pos
		val start = if (resume) app.lumen.player.files.FilesStore.resumeMs(this, item.key) else 0L
		val subsOn = prefs.subtitleMode != 2
		request = PlayRequest(
			uri = Uri.parse(item.uri),
			title = item.name.substringBeforeLast('.'),
			startPositionMs = start,
			subtitles = item.subtitles.mapIndexed { i, s ->
				ExternalSubtitle(Uri.parse(s), name = s.substringAfterLast('/').let { Uri.decode(it) }, language = null, enabled = subsOn && i == 0)
			},
			headers = emptyMap(),
			fileName = item.name,
			callerPackage = null,
		)
		completed = false
		lastKnownPositionMs = 0L
		lastKnownDurationMs = 0L
		subtitleDelayMs = 0L
		audioDelayMs = 0L
		if (prefs.rememberDelays) {
			val (sub, audio) = prefs.delaysFor(request.itemKey)
			subtitleDelayMs = sub
			audioDelayMs = audio
		}
		titleView.text = request.displayTitle
		loadingTitle.text = request.displayTitle
		subtitlesForEngine = request.subtitles
		val next = fileQueue?.getOrNull(pos + 1)
		if (next != null) {
			btnNext.contentDescription = getString(R.string.next_episode) + ":  " + next.name.substringBeforeLast('.')
			btnNext.visibility = View.VISIBLE
		} else btnNext.visibility = View.GONE
		updateResult()
		val kind = if (item.network || fileForceVlc || prefs.engineMode == Prefs.EngineMode.VLC) EngineKind.VLC else EngineKind.EXO
		startEngine(kind, start)
	}

	/** Where you stopped in this file (forgotten again once you've watched it to the end). */
	private fun saveFileResume() {
		val item = fileQueue?.getOrNull(filePos) ?: return
		val position = currentPositionForResult()
		val duration = currentDurationForResult()
		val watched = completed || (duration > 0 && position > duration - 90_000L)
		if (watched) app.lumen.player.files.FilesStore.clearResume(this, item.key)
		else if (position > 20_000L) app.lumen.player.files.FilesStore.saveResume(this, item.key, position)
	}

	/** Next in the folder now (this one is remembered where you stopped). */
	private fun playNextFile(): Boolean {
		val queue = fileQueue ?: return false
		if (filePos + 1 !in queue.indices) return false
		saveFileResume()
		saveDelays()
		hideControls()
		startFile(filePos + 1, resume = true)
		return true
	}

	override fun onStart() {
		super.onStart()
		PhoneLink.here(this)
	}

	override fun onStop() {
		super.onStop()
		PhoneLink.gone(this)
		if (!isFinishing) engine?.pause()
	}

	override fun onDestroy() {
		handler.removeCallbacksAndMessages(null)
		translate.release()
		engine?.listener = null
		engine?.release()
		engine = null
		super.onDestroy()
	}

	private fun hideSystemUi() {
		WindowCompat.setDecorFitsSystemWindows(window, false)
		WindowInsetsControllerCompat(window, window.decorView).apply {
			hide(WindowInsetsCompat.Type.systemBars())
			systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
		}
	}

	private fun bindViews() {
		root = findViewById(R.id.root)
		videoContainer = findViewById(R.id.video_container)
		loading = findViewById(R.id.loading)
		loadingTitle = findViewById(R.id.loading_title)
		buffering = findViewById(R.id.buffering)
		centerIcon = findViewById(R.id.center_icon)
		statsView = findViewById(R.id.stats)
		topBar = findViewById(R.id.top_bar)
		bottomBar = findViewById(R.id.bottom_bar)
		titleView = findViewById(R.id.title)
		subtitleView = findViewById(R.id.subtitle)
		badges = findViewById(R.id.badges)
		clock = findViewById(R.id.clock)
		endsAt = findViewById(R.id.ends_at)
		elapsed = findViewById(R.id.elapsed)
		remaining = findViewById(R.id.remaining)
		timeline = findViewById(R.id.timeline)
		btnPlay = findViewById(R.id.btn_play)
		btnNext = findViewById(R.id.btn_next)
		btnChapters = findViewById(R.id.btn_chapters)
		focusLabel = findViewById(R.id.focus_label)
		engineLabel = findViewById(R.id.engine_label)
		preview = findViewById(R.id.preview)
		previewImage = findViewById(R.id.preview_image)
		previewTime = findViewById(R.id.preview_time)
		previewChapter = findViewById(R.id.preview_chapter)
		skipButton = findViewById(R.id.skip_button)
		toastView = findViewById(R.id.toast)
		panel = findViewById(R.id.panel)
		panelTitle = findViewById(R.id.panel_title)
		panelScroll = findViewById(R.id.panel_scroll)
		panelList = findViewById(R.id.panel_list)
		panelBuilder = PanelBuilder(panelList)
		errorCard = findViewById(R.id.error_card)
		errorMessage = findViewById(R.id.error_message)
		errorActions = findViewById(R.id.error_actions)
		promptCard = findViewById(R.id.prompt_card)
		promptTitle = findViewById(R.id.prompt_title)
		promptMessage = findViewById(R.id.prompt_message)
		promptActions = findViewById(R.id.prompt_actions)
		promptActions2 = findViewById(R.id.prompt_actions_2)
		upNext = findViewById(R.id.up_next)

		topBar.visibility = View.INVISIBLE
		bottomBar.visibility = View.INVISIBLE
		topBar.alpha = 0f
		bottomBar.alpha = 0f

		timeline.listener = this
		btnPlay.setOnClickListener { togglePlayPause() }
		btnNext.setOnClickListener { if (isFile) playNextFile() else playNextEpisodeNow() }
		findViewById<View>(R.id.btn_subtitles).setOnClickListener { openPanel(PanelType.SUBTITLES) }
		findViewById<View>(R.id.btn_audio).setOnClickListener { openPanel(PanelType.AUDIO) }
		findViewById<View>(R.id.btn_sync).setOnClickListener { openPanel(PanelType.SYNC) }
		findViewById<View>(R.id.btn_player).setOnClickListener { openPanel(PanelType.PLAYER) }
		findViewById<View>(R.id.btn_settings).setOnClickListener { openPanel(PanelType.SETTINGS) }
		btnChapters.setOnClickListener { openPanel(PanelType.CHAPTERS) }
		findViewById<View>(R.id.btn_info).setOnClickListener {
			prefs.showStats = !prefs.showStats
			updateStats()
		}
		skipButton.setOnClickListener { onSkipClicked() }

		// Show the name of the focused button next to the row, like the Google TV player.
		val buttons = listOf(R.id.btn_play, R.id.btn_next, R.id.btn_subtitles, R.id.btn_audio,
			R.id.btn_sync, R.id.btn_player, R.id.btn_chapters, R.id.btn_settings, R.id.btn_info)
		val buttonSize = Ui.dp(this, Ui.playerButtonDp(prefs))
		buttons.forEach { id ->
			// Play / pause is the main control, so it's a little bigger than the rest.
			val size = if (id == R.id.btn_play) (buttonSize * 1.22f).toInt() else buttonSize
			findViewById<View>(id).layoutParams = findViewById<View>(id).layoutParams.apply {
				width = size
				height = size
			}
			findViewById<View>(id).setOnFocusChangeListener { view, hasFocus ->
				if (hasFocus) focusLabel.text = view.contentDescription
				else if (bottomBar.findFocus() == null) focusLabel.text = ""
				view.animate().scaleX(if (hasFocus) 1.12f else 1f).scaleY(if (hasFocus) 1.12f else 1f).setDuration(120L).start()
			}
		}
		timeline.setOnFocusChangeListener { _, hasFocus -> if (hasFocus) focusLabel.text = "" }
	}

	// Metadata from Jellyfin (optional) ----------------------------------------------------------

	private suspend fun loadMetadata() {
		subtitlesForEngine = request.subtitles
		val ref = request.jellyfin ?: return
		val token = when {
			prefs.isLinked -> prefs.accessToken
			!ref.apiKey.isNullOrBlank() -> ref.apiKey
			else -> null
		} ?: return
		val userId = if (prefs.isLinked) prefs.userId.orEmpty() else ""
		val newSession = Session(ref.baseUrl, token, userId)
		session = newSession
		metadata = withTimeoutOrNull(4_000L) {
			runCatching { api.item(newSession, ref.itemId, ref.mediaSourceId) }.getOrNull()
		}
		subtitlesForEngine = buildSubtitleList()
		applyMetadata()
		findSkips()
	}

	private fun buildSubtitleList(): List<ExternalSubtitle> {
		val meta = metadata
		val ref = request.jellyfin
		if (request.subtitles.isNotEmpty()) {
			if (meta == null) return request.subtitles
			// Give the subtitles the launching app sent proper names from the server.
			return request.subtitles.map { sub ->
				val index = SUBTITLE_INDEX.find(sub.uri.path ?: "")?.groupValues?.get(1)?.toIntOrNull()
				val info = meta.subtitles.firstOrNull { it.index == index } ?: return@map sub
				sub.copy(name = sub.name ?: info.title, language = sub.language ?: info.language, forced = info.isForced)
			}
		}
		if (meta == null || ref == null) return emptyList()
		val mediaSourceId = meta.mediaSourceId ?: ref.mediaSourceId ?: return emptyList()
		return meta.subtitles.filter { it.isExternal }.mapNotNull { sub ->
			val url = api.subtitleUrl(ref.baseUrl, ref.itemId, mediaSourceId, sub) ?: return@mapNotNull null
			ExternalSubtitle(Uri.parse(url), sub.title, sub.language, enabled = sub.isDefault, forced = sub.isForced)
		}
	}

	private fun applyMetadata() {
		val meta = metadata ?: return
		titleView.text = meta.title
		loadingTitle.text = meta.title
		if (!meta.subtitle.isNullOrBlank()) {
			subtitleView.text = meta.subtitle
			subtitleView.visibility = View.VISIBLE
		}
		timeline.chapterMarksMs = meta.chapters.map { it.startMs }
		updateSegments()
		btnChapters.visibility = if (meta.chapters.size > 1) View.VISIBLE else View.GONE
		val currentSession = session
		val info = meta.trickplay
		if (currentSession != null && info != null) {
			trickplay = TrickplayLoader(api, currentSession, meta.itemId, meta.mediaSourceId, info, lifecycleScope)
			previewImage.layoutParams = previewImage.layoutParams.apply {
				height = (width / (info.width.toFloat() / info.height)).roundToInt()
			}
		}
	}

	// In-app playback: modes (players), switching, up next ------------------------------------

	/** Counts up with each film that is started: an answer about the one before comes too late. */
	private var starting = 0

	private suspend fun startInternal(itemId: String, startMsArg: Long, requested: PlayerMode?) {
		val currentSession = session ?: return
		val mine = ++starting
		loading.visibility = View.VISIBLE
		errorCard.visibility = View.GONE
		val meta = runCatching { api.item(currentSession, itemId, null) }.getOrElse {
			if (mine == starting) showFatal("Couldn’t load this video: ${it.message}")
			return
		}
		if (mine != starting) return // (another one was chosen meanwhile)
		if (meta.isShowOrSeason) {
			// A show (or season) came here instead of an episode: play the right episode of it.
			val seriesId = if (meta.type.equals("Season", ignoreCase = true)) meta.seriesId ?: itemId else itemId
			val seasonId = itemId.takeIf { meta.type.equals("Season", ignoreCase = true) }
			val episode = runCatching { api.episodeToPlay(currentSession, seriesId, seasonId) }.getOrNull()
			if (mine != starting) return
			if (episode == null || episode.id == itemId) {
				showFatal("No episode of ${meta.title} is on the server yet.")
				return
			}
			startInternal(episode.id, -1L, requested)
			return
		}
		internalItemId = itemId
		metadata = meta
		// (Of the one before: closed before the first picture, this one would be saved as stopped there.)
		lastKnownPositionMs = 0L
		lastKnownDurationMs = 0L
		lastEpisodeChecked = false
		findNextEpisode(currentSession, meta, itemId)
		airCard?.let { (it.parent as? ViewGroup)?.removeView(it) }
		airCard = null
		completed = false
		finishing = false
		dismissedSegments.clear()
		autoSkipped.clear()
		activeSegment = null
		foundSegments = emptyList()
		triedModes.clear()
		stutter.reset()
		stutterOffForItem = false
		rememberCandidate = null
		titleView.text = meta.title
		loadingTitle.text = meta.title
		subtitleView.visibility = View.GONE
		applyMetadata()
		findSkips()
		if (prefs.rememberDelays) {
			val (sub, audio) = prefs.delaysFor(itemId)
			subtitleDelayMs = sub
			audioDelayMs = audio
		}
		val startMs = if (startMsArg >= 0) startMsArg else meta.resumeMs
		mode = requested
			?: PlayerMode.fromName(prefs.rememberedPlayerMode(itemId, meta.seriesId))
			?: PlayerMode.fromName(prefs.defaultPlayerMode)
			?: PlayerMode.EXO_DIRECT
		startMode(mode, startMs)
	}

	/** Builds the stream for [newMode] (original file or server transcode) and starts the engine. */
	private suspend fun startMode(newMode: PlayerMode, positionMs: Long) {
		val currentSession = session ?: return
		val itemId = internalItemId ?: return
		val meta = metadata ?: return
		mode = newMode
		loading.visibility = View.VISIBLE
		val mediaSourceId = meta.mediaSourceId
		val url: String
		val playSessionId: String
		val method: String
		val subtitles: List<ExternalSubtitle>
		var sourceId = mediaSourceId
		if (newMode.isTranscode) {
			val info = runCatching { api.transcode(currentSession, itemId, mediaSourceId, newMode.bitrate, positionMs) }.getOrElse {
				if (internalItemId == itemId) showError("The server couldn’t transcode this video (${it.message}).", positionMs)
				return
			}
			if (internalItemId != itemId) return // (another one was chosen meanwhile)
			url = info.url
			playSessionId = info.playSessionId
			sourceId = info.mediaSourceId ?: mediaSourceId
			method = "Transcode"
			// The transcoded stream carries no subtitles, so offer every text track as a file.
			subtitles = meta.subtitles.filter { it.isText }.mapNotNull { sub ->
				val link = api.subtitleUrl(currentSession.baseUrl, itemId, sourceId ?: return@mapNotNull null, sub) ?: return@mapNotNull null
				ExternalSubtitle(Uri.parse(link), sub.title, sub.language, enabled = sub.isDefault || sub.isForced, forced = sub.isForced)
			}
		} else {
			playSessionId = api.newPlaySessionId()
			url = api.directStreamUrl(currentSession, itemId, mediaSourceId, playSessionId)
			method = "DirectPlay"
			subtitles = meta.subtitles.filter { it.isExternal }.mapNotNull { sub ->
				val link = api.subtitleUrl(currentSession.baseUrl, itemId, mediaSourceId ?: return@mapNotNull null, sub) ?: return@mapNotNull null
				ExternalSubtitle(Uri.parse(link), sub.title, sub.language, enabled = sub.isDefault, forced = sub.isForced)
			}
		}
		request = PlayRequest(
			uri = Uri.parse(url),
			title = meta.title,
			startPositionMs = positionMs,
			subtitles = subtitles,
			headers = mapOf("Authorization" to api.authorizationHeader(currentSession.token)),
			fileName = null,
			callerPackage = null,
		)
		subtitlesForEngine = subtitles
		reporter = PlaybackReporter(api, currentSession, itemId, sourceId, playSessionId, method)
		lastReportedPaused = false
		stutter.reset()
		startEngine(if (newMode.engine == PlayerMode.Engine.VLC) EngineKind.VLC else EngineKind.EXO, positionMs)
		engineLabel.text = newMode.label
	}

	/** Switch "player" at the current position. Works from the Player panel and the stutter prompt. */
	private fun switchMode(newMode: PlayerMode, fromPrompt: Boolean = false) {
		val position = currentPositionForResult()
		val previous = mode
		triedModes += previous
		hidePrompt()
		// Clean screen while switching: no panel, no bars, just the loading card.
		closePanel(showBars = false)
		hideControls()
		cancelScrub()
		switching = true
		engine?.pause()
		loadingTitle.text = "Switching to ${newMode.label}…"
		loading.visibility = View.VISIBLE
		stutter.reset()
		stutterSuppressedUntil = SystemClock.elapsedRealtime() + 20_000L
		if (isInternal) {
			val oldSessionId = reporter?.playSessionId
			reporter?.stop(position)
			reporter = null
			if (fromPrompt || newMode != previous) rememberCandidate = newMode
			goodPlaybackMs = 0L
			lifecycleScope.launch {
				// Stop the old server transcode first so the new one gets the server's full attention.
				val currentSession = session
				if (previous.isTranscode && oldSessionId != null && currentSession != null) {
					withTimeoutOrNull(2_500L) { runCatching { api.stopEncoding(currentSession, oldSessionId) } }
				}
				startMode(newMode, position)
			}
		} else {
			mode = newMode
			startEngine(if (newMode.engine == PlayerMode.Engine.VLC) EngineKind.VLC else EngineKind.EXO, position)
			engineLabel.text = newMode.label
		}
	}

	/** Modes that make sense right now: transcoding needs a signed-in Jellyfin item. */
	private fun availableModes(): List<PlayerMode> =
		if (isInternal) PlayerMode.entries else listOf(PlayerMode.EXO_DIRECT, PlayerMode.VLC_DIRECT)

	private fun reportProgress(event: String = "timeupdate") {
		val current = engine ?: return
		reporter?.progress(current.positionMs, !current.isPlaying, event)
	}

	/** End of an episode: offer the next one (Jellyfin-style "Up next"), otherwise close. */
	private fun onPlaybackFinished() {
		if (isFile) {
			completed = true
			saveFileResume()
			val next = fileQueue?.getOrNull(filePos + 1)
			if (next != null && prefs.autoPlayNext) {
				showToast("Next: " + next.name.substringBeforeLast('.'))
				completed = false
				startFile(filePos + 1, resume = true)
			} else finishWithResult(completed = true)
			return
		}
		if (!isInternal) {
			finishWithResult(completed = true)
			return
		}
		val duration = currentDurationForResult()
		reporter?.stop(if (duration > 0) duration else currentPositionForResult())
		reporter = null
		val meta = metadata
		val currentSession = session
		if (meta == null || currentSession == null || !meta.isEpisode || meta.seriesId == null || !prefs.autoPlayNext) {
			finishWithResult(completed = true)
			return
		}
		lifecycleScope.launch {
			val next = runCatching { api.nextEpisode(currentSession, meta.seriesId, meta.itemId) }.getOrNull()
			if (next == null) finishWithResult(completed = true) else showUpNext(next)
		}
	}

	// Download subtitles ---------------------------------------------------------------------------------

	private fun downloadSubtitles() {
		val last = prefs.subtitleDownloadLanguage ?: "Swedish"
		val languages = app.lumen.player.util.SubtitleFinder.LANGUAGES.sortedBy { if (it.english == last) 0 else 1 }
		val wasPlaying = engine?.isPlaying == true
		engine?.pause()
		android.app.AlertDialog.Builder(this)
			.setTitle("Download subtitles in…")
			.setItems(languages.map { it.english }.toTypedArray()) { _, which ->
				val language = languages[which]
				prefs.subtitleDownloadLanguage = language.english
				searchSubtitles(language, wasPlaying)
			}
			.setNegativeButton("Cancel") { _, _ -> if (wasPlaying) engine?.play() }
			.setOnCancelListener { if (wasPlaying) engine?.play() }
			.show()
	}

	private fun searchSubtitles(language: app.lumen.player.util.SubLanguage, wasPlaying: Boolean) {
		val waiting = android.app.AlertDialog.Builder(this)
			.setTitle("Searching ${language.english} subtitles…")
			.setMessage("OpenSubtitles, Addic7ed and your server")
			.show()
		val job = lifecycleScope.launch {
			val meta = metadata
			val currentSession = session
			val target = (if (meta != null && currentSession != null) runCatching { api.subtitleTarget(currentSession, meta.itemId) }.getOrNull() else null)
				?: app.lumen.player.jellyfin.SubtitleTarget(
					title = meta?.title ?: request.title.orEmpty(), year = null, imdb = null, isEpisode = false,
					seriesName = null, seriesImdb = null, season = null, episode = null,
				)
			val results = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
				kotlinx.coroutines.coroutineScope {
					val openSubs = async { runCatching { app.lumen.player.util.SubtitleFinder.openSubtitles(target, language) }.getOrDefault(emptyList()) }
					val addic7ed = async { runCatching { app.lumen.player.util.SubtitleFinder.gestdown(target, language) }.getOrDefault(emptyList()) }
					val server = async {
						if (meta == null || currentSession == null) emptyList() else runCatching {
							api.remoteSubtitles(currentSession, meta.itemId, language.iso3).mapNotNull { o ->
								val id = o.optString("Id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
								app.lumen.player.util.OnlineSubtitle(
									source = o.optString("ProviderName").ifBlank { "Server" } + " (server)",
									release = o.optString("Name"),
									language = language.english,
									format = o.optString("Format").lowercase(),
									downloads = o.optInt("DownloadCount"),
									hearingImpaired = o.optBoolean("HearingImpaired"),
									url = null,
									serverId = id,
								)
							}
						}.getOrDefault(emptyList())
					}
					openSubs.await().take(40) + addic7ed.await().take(20) + server.await().take(20)
				}
			}
			waiting.dismiss()
			if (results.isEmpty()) {
				showToast("No ${language.english} subtitles found for this video")
				if (wasPlaying) engine?.play()
				return@launch
			}
			showSubtitleResults(language, results, wasPlaying)
		}
		waiting.setOnCancelListener {
			job.cancel()
			if (wasPlaying) engine?.play()
		}
	}

	private fun showSubtitleResults(language: app.lumen.player.util.SubLanguage, results: List<app.lumen.player.util.OnlineSubtitle>, wasPlaying: Boolean) {
		val labels = results.map { r ->
			val facts = listOfNotNull(
				r.source,
				r.format.uppercase().ifBlank { null },
				if (r.downloads > 0) "${r.downloads} downloads" else null,
				if (r.hearingImpaired) "hearing impaired" else null,
			).joinToString("  ·  ")
			"${r.release.ifBlank { "(no name)" }}\n$facts"
		}
		android.app.AlertDialog.Builder(this)
			.setTitle("${language.english} subtitles (${results.size})")
			.setItems(labels.toTypedArray()) { _, which -> fetchSubtitle(language, results[which], wasPlaying) }
			.setNegativeButton("Cancel") { _, _ -> if (wasPlaying) engine?.play() }
			.setOnCancelListener { if (wasPlaying) engine?.play() }
			.show()
	}

	/** Downloads the pick, adds it to the subtitles and turns it on (the player restarts where it was). */
	private fun fetchSubtitle(language: app.lumen.player.util.SubLanguage, choice: app.lumen.player.util.OnlineSubtitle, wasPlaying: Boolean) {
		showToast("Downloading subtitles…")
		lifecycleScope.launch {
			val position = engine?.positionMs?.takeIf { it > 0 } ?: lastKnownPositionMs
			try {
				var savedNote = "${language.english} subtitles on"
				val sub = if (choice.serverId != null) serverSubtitle(language, choice.serverId) else {
					val text = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { app.lumen.player.util.SubtitleFinder.download(choice, language) }
					val format = choice.format.ifBlank { "srt" }
					// Saved on the server, next to the video (when this account may), so it's there for good.
					val (uploaded, onServer) = saveSubtitleOnServer(language, format, text, choice.hearingImpaired)
					if (onServer != null) {
						savedNote = "${language.english} subtitles on · saved next to the video"
						onServer
					} else {
						// Not allowed (or no server): only for watching now, in a temporary file.
						val dir = java.io.File(cacheDir, "subs").apply { mkdirs() }
						dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 7L * 86_400_000L }?.forEach { it.delete() }
						val name = (metadata?.itemId ?: "video").take(32)
						val file = java.io.File(dir, "$name-${language.os}-${System.currentTimeMillis()}.$format")
						kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { file.writeText(text, Charsets.UTF_8) }
						savedNote = when {
							uploaded -> "${language.english} subtitles on · saved next to the video (the server lists it in a moment)"
							metadata != null && session != null -> "${language.english} subtitles on · only for now (this account can't save subtitles on the server)"
							else -> savedNote
						}
						ExternalSubtitle(Uri.fromFile(file), "${language.english} · ${choice.source}", language.iso3, enabled = true)
					}
				}
				leaveTranslation()
				subtitlesForEngine = subtitlesForEngine.map { it.copy(enabled = false) } + sub
				startEngine(engineKind, position)
				showToast(savedNote)
			} catch (e: kotlinx.coroutines.CancellationException) {
				throw e
			} catch (e: Exception) {
				showToast("Couldn’t get the subtitles: ${e.message ?: e.javaClass.simpleName}")
				if (wasPlaying) engine?.play()
			}
		}
	}

	/**
	 * Uploads a downloaded subtitle to Jellyfin, which saves it next to the video. Returns whether the
	 * server took it, and the server's copy to play (null when it isn't listed yet, or wasn't saved).
	 */
	private suspend fun saveSubtitleOnServer(
		language: app.lumen.player.util.SubLanguage,
		format: String,
		text: String,
		hearingImpaired: Boolean,
	): Pair<Boolean, ExternalSubtitle?> {
		val meta = metadata ?: return false to null
		val currentSession = session ?: return false to null
		val before = meta.subtitles.map { it.index }.toSet()
		runCatching { api.uploadSubtitle(currentSession, meta.itemId, language.iso3, format, text, hearingImpaired) }.getOrElse { return false to null }
		// The server adds it to the video's subtitles in a moment: play that copy.
		repeat(8) {
			kotlinx.coroutines.delay(1_200L)
			val fresh = runCatching { api.item(currentSession, meta.itemId, meta.mediaSourceId) }.getOrNull() ?: return@repeat
			val added = fresh.subtitles.firstOrNull { it.isExternal && it.index !in before } ?: return@repeat
			val sourceId = fresh.mediaSourceId ?: meta.mediaSourceId ?: return@repeat
			val url = api.subtitleUrl(currentSession.baseUrl, meta.itemId, sourceId, added) ?: return@repeat
			metadata = fresh
			return true to ExternalSubtitle(Uri.parse(url), added.title.ifBlank { "${language.english} · saved" }, added.language ?: language.iso3, enabled = true)
		}
		return true to null
	}

	/** The server's own subtitle plugins: the server saves the file next to the video, then we play it from there. */
	private suspend fun serverSubtitle(language: app.lumen.player.util.SubLanguage, subtitleId: String): ExternalSubtitle {
		val meta = metadata ?: throw java.io.IOException("Nothing playing")
		val currentSession = session ?: throw java.io.IOException("Not signed in")
		val before = meta.subtitles.map { it.index }.toSet()
		api.downloadRemoteSubtitle(currentSession, meta.itemId, subtitleId)
		repeat(8) {
			kotlinx.coroutines.delay(1_500L)
			val fresh = runCatching { api.item(currentSession, meta.itemId, meta.mediaSourceId) }.getOrNull() ?: return@repeat
			val added = fresh.subtitles.firstOrNull { it.isExternal && it.index !in before } ?: return@repeat
			val sourceId = fresh.mediaSourceId ?: meta.mediaSourceId ?: return@repeat
			val url = api.subtitleUrl(currentSession.baseUrl, meta.itemId, sourceId, added) ?: return@repeat
			metadata = fresh
			return ExternalSubtitle(Uri.parse(url), added.title.ifBlank { "${language.english} · server" }, added.language ?: language.iso3, enabled = true)
		}
		throw java.io.IOException("the server saved it, it shows up the next time you play this")
	}

	// Auto-translate (experimental): subtitles in another language, made on Li'Server --------------------

	private fun translateKey(): String = internalItemId ?: if (::request.isInitialized) request.itemKey else ""

	private val translateHost = object : AutoTranslate.Host {
		override val engine: PlayerEngine? get() = this@PlayerActivity.engine
		override val subtitleDelayMs: Long get() = this@PlayerActivity.subtitleDelayMs
		override val playbackSpeed: Float get() = speed
		override val positionMs: Long get() = this@PlayerActivity.engine?.positionMs?.takeIf { it > 0 } ?: lastKnownPositionMs
		override suspend fun translationSource(target: TranslateLanguage, tell: (String) -> Unit) = this@PlayerActivity.translationSource(target, tell)
		override suspend fun keepFound(language: TranslateLanguage, source: AutoTranslate.Source): Boolean {
			val known = app.lumen.player.util.SubtitleFinder.LANGUAGES.firstOrNull { it.english == language.name } ?: return false
			return saveSubtitleOnServer(known, source.format, source.text, hearingImpaired = false).first
		}
		override fun showMessage(text: String) {
			showToast(text)
			// A new file next to the video: Jellyfin lists it when it has looked again.
			val meta = metadata
			val currentSession = session
			if (translate.state == AutoTranslate.State.READY && translate.status.contains("saved") && meta != null && currentSession != null) {
				lifecycleScope.launch { runCatching { api.lookAgain(currentSession, meta.itemId) } }
			}
		}
		override fun translationChanged() {
			if (panelType != PanelType.SUBTITLES) return
			// Only the line that says how far it is; the rest of the menu stays as it is under your thumb.
			val row = translateRow
			val detail = row?.findViewById<TextView>(R.id.row_detail)
			if (row == null || detail == null || row.getTag(R.id.row_check) != translate.on) refreshPanel(0L)
			else {
				detail.text = translate.status
				detail.visibility = if (translate.status.isBlank()) View.GONE else View.VISIBLE
			}
		}
	}

	/** The film's own subtitle in this language (or one close enough), a real one before one that was translated earlier. */
	private fun ownSubtitle(language: TranslateLanguage): app.lumen.player.engine.TrackOption? {
		val current = engine ?: return null
		val names = language.close.mapNotNull { Formatters.language(it) }
		return readableNames(current.subtitleTracks(), metadata?.subtitles.orEmpty(), subtitlesForEngine)
			.filter { track -> track.supported && names.any { track.title.startsWith(it, ignoreCase = true) } && !NOT_ALL.containsMatchIn(track.title + " " + track.detail) }
			.minByOrNull { if (it.title.contains(AutoTranslate.FILE_MARK, ignoreCase = true) || it.detail.contains(AutoTranslate.FILE_MARK)) 1 else 0 }
	}

	/** A film starts: its own subtitles in your language, else translated ones (when you turned that on). */
	private fun autoTranslate() {
		val language = AutoTranslate.language(prefs.autoTranslate) ?: return
		val key = translateKey()
		if (isLive || key.isEmpty() || translateOffFor == key || translate.item == key && translate.state != AutoTranslate.State.OFF) return
		val own = ownSubtitle(language)
		if (own != null) {
			if (!own.selected) engine?.selectSubtitleTrack(own.id)
			return
		}
		translate.start(key, language, byHand = false)
	}

	/** You chose another subtitle, or none: that counts for this film. */
	private fun leaveTranslation() {
		if (prefs.autoTranslate.isEmpty()) return
		translateOffFor = translateKey()
		translate.stop(back = false)
	}

	private fun translateRows(b: PanelBuilder) {
		b.header("Auto-translate · experimental")
		b.option("Don’t translate", selected = prefs.autoTranslate.isEmpty()) {
			prefs.autoTranslate = ""
			translateOffFor = null
			translate.stop(back = true)
			refreshPanel()
		}
		translateRow = null
		AutoTranslate.LANGUAGES.forEach { language ->
			val chosen = prefs.autoTranslate == language.code
			val detail = when {
				!chosen -> null
				translate.target === language -> translate.status
				translateOffFor == translateKey() -> "Not for this film: press to turn it on"
				else -> ownSubtitle(language)?.let { "This film has them: ${it.title}" }
			}
			val row = b.option(language.name, detail, selected = chosen) { chooseTranslation(language) }
			if (chosen) {
				translateRow = row
				row.setTag(R.id.row_check, translate.on)
			}
		}
		b.note("Li’Server makes them from the film’s own subtitles, which stay as they are, or from English ones found online. A film that has none anywhere: it listens to what is said. They are saved in the film’s folder. The language stays on for everything you watch.")
	}

	private fun chooseTranslation(language: TranslateLanguage) {
		prefs.autoTranslate = language.code
		translateOffFor = null
		val own = ownSubtitle(language)
		if (own != null) {
			translate.stop(back = false)
			engine?.selectSubtitleTrack(own.id)
			showToast("This film has them: ${own.title}")
		} else {
			translate.start(translateKey(), language, byHand = true)
		}
		refreshPanel()
	}

	/** The best subtitle to translate from: English first (or Serbian for Bosnian), the whole film, without sounds in brackets if there is a choice. */
	private suspend fun translationSource(target: TranslateLanguage, tell: (String) -> Unit): AutoTranslate.Source {
		val meta = metadata
		val currentSession = session
		val title = listOfNotNull(meta?.title ?: request.displayTitle, meta?.subtitle).joinToString("  ")
		val sourceId = meta?.mediaSourceId
		if (meta != null && currentSession != null && sourceId != null) {
			val texts = meta.subtitles.filter { it.isText && !it.isForced && !NOT_ALL.containsMatchIn(it.title) && !it.title.contains(AutoTranslate.FILE_MARK) }
			// The film has them after all, only the player doesn't list them.
			texts.firstOrNull { Formatters.languageCode(it.language) in target.close }?.let { own ->
				tell("Reading the film’s ${target.name} subtitles…")
				return AutoTranslate.Source(api.subtitleText(currentSession, meta.itemId, sourceId, own.index), "srt", own.language, title, meta.filePath, ready = true)
			}
			val best = texts
				.minWithOrNull(compareBy({ sub ->
					when (Formatters.languageCode(sub.language)) {
						"sr" -> if (target.code == "bs") 0 else 3
						"en" -> 1
						null -> 4
						else -> 3
					}
				}, { if (SDH.containsMatchIn(it.title)) 1 else 0 }, { if (it.isExternal) 0 else 1 }, { it.index }))
			if (best != null) {
				tell("Reading the film’s ${Formatters.language(best.language) ?: "own"} subtitles…")
				val text = api.subtitleText(currentSession, meta.itemId, sourceId, best.index)
				return AutoTranslate.Source(text, "srt", best.language, title, meta.filePath)
			}
			tell("No subtitles as text in this film: looking for English ones online…")
			// None online either: Li'Server listens to the film and writes them itself.
			val english = onlineEnglish(currentSession, meta) ?: return AutoTranslate.Source("", "", null, title, meta.filePath, listen = true)
			return AutoTranslate.Source(english, "srt", "eng", title, meta.filePath, ready = target.code == "en", found = true)
		}
		// A file from the TV, a USB stick or the network: the subtitle file next to it.
		val file = subtitlesForEngine.firstOrNull { it.uri.scheme in setOf("file", "content", "http", "https") }
		if (file == null) {
			// From a network share, so perhaps from Li'Server's own library (only the path, never the sign-in in the address).
			val path = request.uri.takeIf { it.scheme == "smb" }?.path ?: throw AutoTranslate.Stop("there is no subtitle file to translate from")
			return AutoTranslate.Source("", "", null, title, path, listen = true)
		}
		tell("Reading ${file.name ?: "the subtitle file"}…")
		val bytes = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
			if (file.uri.scheme == "http" || file.uri.scheme == "https") java.net.URL(file.uri.toString()).openStream().use { it.readBytes() }
			else contentResolver.openInputStream(file.uri)?.use { it.readBytes() }
		} ?: throw AutoTranslate.Stop("the subtitle file can't be read")
		return AutoTranslate.Source(app.lumen.player.util.SubtitleFinder.text(bytes), file.uri.lastPathSegment?.substringAfterLast('.', "srt") ?: "srt", file.language, title, null)
	}

	/** The English subtitle that fits this file best, from the free sites, as SubRip text. */
	private suspend fun onlineEnglish(currentSession: Session, meta: ItemMetadata): String? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
		val finder = app.lumen.player.util.SubtitleFinder
		val english = finder.LANGUAGES.first { it.os == "eng" }
		val target = runCatching { api.subtitleTarget(currentSession, meta.itemId) }.getOrNull() ?: return@withContext null
		val found = runCatching { finder.openSubtitles(target, english) }.getOrDefault(emptyList()) + runCatching { finder.gestdown(target, english) }.getOrDefault(emptyList())
		val words = { text: String -> text.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length > 1 }.toSet() }
		val name = words(meta.filePath?.replace('\\', '/')?.substringAfterLast('/').orEmpty())
		// The same release has the same timing: as many words of the file's name as possible, then the most downloaded.
		found.sortedWith(compareByDescending<app.lumen.player.util.OnlineSubtitle> { words(it.release).intersect(name).size }.thenBy { it.hearingImpaired }.thenByDescending { it.downloads })
			.take(4).firstNotNullOfOrNull { choice -> runCatching { app.lumen.player.util.SubtitleText.clean(finder.download(choice, english)) }.getOrNull()?.takeIf { it.isNotBlank() } }
	}

	// Last episode: when the next one airs ------------------------------------------------------------

	/** About a minute before the end of the newest episode you have: when does the next one air? */
	private fun checkLastEpisode() {
		lastEpisodeChecked = true
		val meta = metadata ?: return
		val currentSession = session ?: return
		val seriesId = meta.seriesId ?: return
		if (!meta.isEpisode) return
		lifecycleScope.launch {
			val next = runCatching { api.nextEpisode(currentSession, seriesId, meta.itemId) }.getOrNull()
			// There's a next episode to watch: "Up next" takes care of it at the end.
			if (next != null && !next.locationType.equals("Virtual", ignoreCase = true)) return@launch
			val info = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
				val ids = runCatching { api.seriesIds(currentSession, seriesId) }.getOrNull()
				val maze = runCatching { app.lumen.player.util.TvMaze.next(ids?.first, ids?.second) }.getOrNull()
				val virtualAt = next?.let { Formatters.epochMs(it.premiereDate) }?.takeIf { it > System.currentTimeMillis() - 86_400_000L }
				when {
					maze?.airsAtMs != null -> maze
					next != null && virtualAt != null -> app.lumen.player.util.NextAiring(virtualAt, next.parentIndex, next.index, next.name, false)
					else -> app.lumen.player.util.NextAiring(null, null, null, null, ended = maze?.ended ?: ids?.third.equals("Ended", ignoreCase = true))
				}
			}
			if (!isFinishing && upNext.visibility != View.VISIBLE) showAirCard(info)
		}
	}

	private fun showAirCard(info: app.lumen.player.util.NextAiring) {
		val root = upNext.parent as? FrameLayout ?: return
		airCard?.let { root.removeView(it) }
		val headline = when {
			info.airsAtMs != null -> "Next episode airs ${Formatters.airDate(info.airsAtMs)}"
			info.ended -> "That was the final episode"
			else -> "You’re all caught up"
		}
		val detail = when {
			info.airsAtMs != null -> listOfNotNull(
				if (info.season != null && info.episode != null) "S${info.season} · E${info.episode}" else null,
				info.name,
			).joinToString("  ·  ").ifBlank { null }
			info.ended -> "The series has ended."
			else -> "No date for the next episode yet."
		}
		val card = LinearLayout(this).apply {
			orientation = LinearLayout.VERTICAL
			background = ContextCompat.getDrawable(this@PlayerActivity, R.drawable.bg_hud)
			setPadding(Ui.dp(context, 22), Ui.dp(context, 14), Ui.dp(context, 24), Ui.dp(context, 16))
			elevation = Ui.dp(context, 12).toFloat()
			alpha = 0f
			translationX = Ui.dp(context, 40).toFloat()
		}
		card.addView(TextView(this).apply {
			text = "LAST EPISODE"
			letterSpacing = 0.16f
			typeface = Ui.bold(context)
			setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f)
			setTextColor(Ui.color(this@PlayerActivity, R.attr.lumenAccent))
		})
		card.addView(TextView(this).apply {
			text = headline
			typeface = Ui.bold(context)
			setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 18f)
			setTextColor(Ui.color(this@PlayerActivity, R.attr.lumenText))
			setPadding(0, Ui.dp(context, 4), 0, 0)
		})
		detail?.let { line ->
			card.addView(TextView(this).apply {
				text = line
				setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13.5f)
				setTextColor(Ui.color(this@PlayerActivity, R.attr.lumenText2))
				setPadding(0, Ui.dp(context, 3), 0, 0)
			})
		}
		root.addView(card, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, android.view.Gravity.TOP or android.view.Gravity.END).apply {
			setMargins(0, Ui.dp(this@PlayerActivity, 36), Ui.dp(this@PlayerActivity, 40), 0)
		})
		airCard = card
		card.animate().alpha(1f).translationX(0f).setDuration(450L).start()
		card.postDelayed({
			card.animate().alpha(0f).translationX(Ui.dp(this, 40).toFloat()).setDuration(400L).withEndAction {
				root.removeView(card)
				if (airCard === card) airCard = null
			}.start()
		}, 20_000L)
	}

	private fun showUpNext(next: app.lumen.player.jellyfin.JfItem) {
		val currentSession = session ?: return
		upNextId = next.id
		hideControls()
		upNext.visibility = View.VISIBLE
		findViewById<TextView>(R.id.up_next_title).text = listOfNotNull(next.episodeCode, next.name).joinToString("  —  ")
		Images.load(findViewById(R.id.up_next_image), api.thumbUrl(currentSession, next, 480))
		val actionsRow = findViewById<LinearLayout>(R.id.up_next_actions)
		actionsRow.removeAllViews()
		val playNow = Pills.create(actionsRow, "Play now", R.drawable.ic_play)
		playNow.setOnClickListener { playNext(next.id) }
		Pills.create(actionsRow, "Close").setOnClickListener { finishWithResult(completed = true) }
		playNow.requestFocus()
		upNextCountdown = 10
		upNextJob?.cancel()
		upNextJob = lifecycleScope.launch {
			while (upNextCountdown > 0) {
				playNow.text = "Play now ($upNextCountdown)"
				kotlinx.coroutines.delay(1_000L)
				upNextCountdown--
			}
			playNext(next.id)
		}
	}

	/** The Next episode button shows only for an episode whose next one has a file on the server. */
	private fun findNextEpisode(currentSession: app.lumen.player.jellyfin.Session, meta: ItemMetadata, itemId: String) {
		nextEpisodeId = null
		btnNext.visibility = View.GONE
		val seriesId = meta.seriesId
		if (!meta.isEpisode || seriesId == null) return
		lifecycleScope.launch {
			val next = runCatching { api.nextEpisode(currentSession, seriesId, itemId) }.getOrNull() ?: return@launch
			if (next.locationType.equals("Virtual", ignoreCase = true) || internalItemId != itemId || isFinishing) return@launch
			nextEpisodeId = next.id
			btnNext.contentDescription = getString(R.string.next_episode) +
				listOfNotNull(next.episodeCode, next.name).joinToString("  \u2014  ").let { if (it.isEmpty()) "" else ":  $it" }
			btnNext.visibility = View.VISIBLE
		}
	}

	/** Next episode button: the next one starts now; this one is saved where you stopped (like stopping it). */
	private fun playNextEpisodeNow() {
		val id = nextEpisodeId ?: return
		reporter?.stop(currentPositionForResult())
		reporter = null
		hideControls()
		playNext(id)
	}

	private fun playNext(itemId: String, startMs: Long = -1L) {
		upNextJob?.cancel()
		upNext.visibility = View.GONE
		saveDelays()
		lifecycleScope.launch { startInternal(itemId, startMs, null) }
	}

	// From the phone ([PhoneLink]): Lolflix there is the remote ---------------------------------------------

	private var upNextId: String? = null
	/** What the phone asked for, until its film is there. */
	private var phoneWants: String? = null

	override fun phoneState(): JSONObject {
		val o = JSONObject()
		if (finishing) return o
		val current = engine
		val waits = errorCard.visibility != View.VISIBLE && upNext.visibility != View.VISIBLE && (loading.visibility == View.VISIBLE || firstFrameShown && current?.isBuffering == true)
		o.put("id", JellyfinApi.normalizeId(phoneWants ?: internalItemId) ?: return o.put("title", if (::request.isInitialized) request.displayTitle else ""))
		val at = if (phoneWants != null) 0L else if (firstFrameShown) currentPositionForResult() else if (::request.isInitialized) request.startPositionMs else 0L
		o.put("pos", at).put("len", if (phoneWants == null) currentDurationForResult().takeIf { it > 0 } ?: metadata?.runtimeMs ?: 0L else 0L)
		o.put("playing", current?.isPlaying == true).put("loading", waits || phoneWants != null)
		o.put("next", nextEpisodeId != null || upNext.visibility == View.VISIBLE)
		if (errorCard.visibility == View.VISIBLE) o.put("error", errorMessage.text.toString().take(200))
		return o
	}

	override fun phoneTracks(): JSONObject {
		val current = engine
		fun list(all: List<app.lumen.player.engine.TrackOption>) = JSONArray().apply {
			all.filter { it.supported }.take(60).forEach { put(JSONObject().put("id", it.id).put("name", it.title.take(80)).put("on", it.selected)) }
		}
		if (current == null || !firstFrameShown) return JSONObject().put("audio", JSONArray()).put("subs", JSONArray())
		val subs = list(readableNames(current.subtitleTracks(), metadata?.subtitles.orEmpty(), subtitlesForEngine))
		if (translate.on) {
			for (i in 0 until subs.length()) subs.getJSONObject(i).put("on", false)
			subs.put(JSONObject().put("id", TRANSLATED).put("name", "${translate.target?.name ?: "Your language"}, translated").put("on", true))
		}
		return JSONObject().put("audio", list(readableNames(current.audioTracks(), emptyList()))).put("subs", subs)
	}

	override fun phoneDoes(what: String, o: JSONObject): Boolean {
		val current = engine
		when (what) {
			"play" -> {
				val id = o.optString("id")
				if (!isInternal || finishing) return false
				val at = o.optLong("at", -1L)
				if (JellyfinApi.normalizeId(id) != JellyfinApi.normalizeId(internalItemId) || errorCard.visibility == View.VISIBLE || upNext.visibility == View.VISIBLE) phonePlays(id, at)
				else if (firstFrameShown) {
					// The one that is on already.
					if (at >= 0) phoneDoes("seek", JSONObject().put("to", at))
					if (current?.isPlaying == false) current.play()
				}
			}
			"pause" -> if (current?.isPlaying == true) togglePlayPause()
			"resume" -> if (upNext.visibility == View.VISIBLE) upNextId?.let { playNext(it) } else if (current != null && !current.isPlaying) togglePlayPause()
			"seek" -> {
				if (current == null || !firstFrameShown) return true
				cancelScrub()
				val duration = current.durationMs
				val target = o.optLong("to").coerceIn(0L, if (duration > 2_000L) duration - 1_000L else Long.MAX_VALUE)
				seekEngine(target)
				timeline.positionMs = target
				if (panelType == null && upNext.visibility != View.VISIBLE && promptCard.visibility != View.VISIBLE) showSeekBar()
				handler.postDelayed({ reportProgress() }, 1_500L)
			}
			"next" -> if (upNext.visibility == View.VISIBLE) upNextId?.let { playNext(it) } else playNextEpisodeNow()
			"stop" -> finishWithResult(completed = false)
			"audio" -> current?.audioTracks()?.firstOrNull { it.id == o.optString("id") }?.let { current.selectAudioTrack(it.id) }
			"subtitle" -> {
				val id = o.optString("id")
				if (id == TRANSLATED) return true
				if (current == null || id.isNotEmpty() && current.subtitleTracks().none { it.id == id }) return true
				leaveTranslation()
				current.selectSubtitleTrack(id.ifEmpty { null })
			}
		}
		return true
	}

	/** Another film, in this player. The one before is saved where it was. */
	private fun phonePlays(id: String, startMs: Long) {
		phoneWants = id
		reporter?.stop(currentPositionForResult())
		reporter = null
		internalItemId = id
		skipsJob?.cancel()
		hidePrompt()
		if (panelType != null) closePanel(showBars = false)
		cancelScrub()
		hideControls()
		hideSkip()
		engine?.pause()
		errorCard.visibility = View.GONE
		loadingTitle.text = getString(R.string.loading)
		loading.visibility = View.VISIBLE
		upNextJob?.cancel()
		upNext.visibility = View.GONE
		saveDelays()
		lifecycleScope.launch {
			try {
				startInternal(id, startMs, null)
			} finally {
				if (phoneWants == id) phoneWants = null
			}
		}
	}

	private fun showFatal(message: String) {
		Reports.send(prefs, "playback-fatal", "${internalItemId}:$message", mapOf("message" to message, "item" to internalItemId, "title" to metadata?.title))
		loading.visibility = View.GONE
		errorMessage.text = message
		errorActions.removeAllViews()
		addErrorAction("Close") { finishWithResult(completed = false) }.requestFocus()
		errorCard.visibility = View.VISIBLE
	}

	// Stutter detection ------------------------------------------------------------------------

	override fun onEngineRebuffer() {
		val now = SystemClock.elapsedRealtime()
		if (!firstFrameShown || scrubbing || now - lastSeekAt < 4_000L) return
		stutter.rebuffer(now)
		checkStutter()
	}

	/** Dropped frames are sampled from the engine's counters in [tick] instead (works for VLC too). */
	override fun onEngineDroppedFrames(count: Int, elapsedMs: Long) = Unit

	/** Called once a second while playing. */
	private fun sampleStutter(current: PlayerEngine) {
		val now = SystemClock.elapsedRealtime()
		val settled = firstFrameShown && !switching && !scrubbing && now - lastSeekAt > 4_000L
		stutter.sample(now, current.frameCounters(), settled && current.isBuffering && current.isPlaying)
		if (settled && now - firstFrameAt > 8_000L) checkStutter()
	}

	/** Every seek goes through here so stutter detection ignores the catch-up right after it. */
	private fun seekEngine(target: Long) {
		lastSeekAt = SystemClock.elapsedRealtime()
		stutter.resetFrames()
		engine?.seekTo(target)
	}

	private fun checkStutter() {
		val now = SystemClock.elapsedRealtime()
		if (prefs.stutterDetection == 0 || stutterOffForItem || promptCard.visibility == View.VISIBLE) return
		if (now < stutterSuppressedUntil || panelType != null || errorCard.visibility == View.VISIBLE) return
		val kind = stutter.check(now, prefs.stutterDetection) ?: return
		stutter.reset()
		rememberCandidate = null
		goodPlaybackMs = 0L
		showStutterPrompt(kind)
	}

	private fun showStutterPrompt(kind: StutterMonitor.Kind) {
		val network = kind == StutterMonitor.Kind.NETWORK
		val suggestions = PlayerMode.suggestions(mode, network, triedModes + mode, canTranscode = isInternal)
		if (controlsVisible) hideControls()
		promptTitle.text = "Playback is stuttering"
		promptMessage.text = if (network) {
			"The video keeps stopping to buffer — the connection may be too slow for this file. Try another player:"
		} else {
			"Frames are being dropped — the decoder is struggling with this file. Try another player:"
		} + if (suggestions.isEmpty()) "\nYou’ve tried every player for this video. The lowest bitrate is usually the safest." else ""
		promptActions.removeAllViews()
		promptActions2.removeAllViews()
		val choices = suggestions.ifEmpty { listOf(PlayerMode.EXO_4).filter { isInternal && it != mode } }
		choices.forEach { option ->
			Pills.create(promptActions, option.label, R.drawable.ic_pl_switch).setOnClickListener { switchMode(option, fromPrompt = true) }
		}
		Pills.create(promptActions2, "Keep playing").setOnClickListener {
			hidePrompt()
			stutterSuppressedUntil = SystemClock.elapsedRealtime() + 120_000L
		}
		Pills.create(promptActions2, "Don’t ask for this video").setOnClickListener {
			hidePrompt()
			stutterOffForItem = true
		}
		Pills.create(promptActions2, "All players…").setOnClickListener {
			hidePrompt()
			openPanel(PanelType.PLAYER)
		}
		promptCard.visibility = View.VISIBLE
		(promptActions.getChildAt(0) ?: promptActions2.getChildAt(0))?.requestFocus()
	}

	private fun hidePrompt() {
		if (promptCard.visibility == View.VISIBLE) promptCard.visibility = View.GONE
	}

	// Engine ------------------------------------------------------------------------------------

	private fun startEngine(kind: EngineKind, startPositionMs: Long) {
		engine?.let {
			it.listener = null
			it.release()
		}
		engine = null
		videoContainer.removeAllViews()
		makeRoomForPanel(false)
		handler.removeCallbacks(stuckCheck)
		if (!isLive) handler.postDelayed(stuckCheck, 40_000L)
		errorCard.visibility = View.GONE
		loading.visibility = View.VISIBLE
		firstFrameShown = false
		engineKind = kind
		if (!isInternal) mode = if (kind == EngineKind.VLC) PlayerMode.VLC_DIRECT else PlayerMode.EXO_DIRECT

		val newEngine = try {
			when (kind) {
				EngineKind.EXO -> ExoEngine(this, prefs, request.headers)
				EngineKind.VLC -> VlcEngine(this, prefs)
			}
		} catch (t: Throwable) {
			showError("Couldn't start the ${if (kind == EngineKind.EXO) "ExoPlayer" else "VLC"} engine: ${t.message}", startPositionMs)
			return
		}
		engine = newEngine
		engineLabel.text = newEngine.name
		newEngine.listener = this
		newEngine.attach(videoContainer)
		if (translate.item != translateKey()) translate.stop(back = false)
		translate.attach(newEngine.pictureFrame ?: videoContainer)
		newEngine.setScaleMode(scaleMode)
		try {
			newEngine.load(request, subtitlesForEngine, startPositionMs)
		} catch (t: Throwable) {
			// A stream the engine can't even start (an unknown format): never close the app over it.
			if (isLive && liveSources.size > 1) {
				liveSourceFailed(t.message ?: t.javaClass.simpleName, canFallback = kind == EngineKind.EXO)
				return
			}
			if (isLive && kind == EngineKind.EXO) {
				showToast("Trying VLC for this channel")
				startEngine(EngineKind.VLC, 0L)
				return
			}
			showError("Couldn't start this stream with ${newEngine.name} (${t.message ?: t.javaClass.simpleName}).", startPositionMs)
			return
		}
		applySyncAndSpeed(newEngine)
	}

	/**
	 * The audio delay the engine gets: yours for this video, plus this TV's VLC offset when VLC plays
	 * the original file (Settings › Player › VLC sound offset, -0.275 s unless changed).
	 */
	private fun engineAudioDelayMs(): Long =
		audioDelayMs + if (engineKind == EngineKind.VLC && !mode.isTranscode) prefs.vlcAudioOffsetMs.toLong() else 0L

	/** Nothing on screen 40 s after starting (and no error): report what the engine was doing. */
	private val stuckCheck = Runnable {
		val current = engine ?: return@Runnable
		if (firstFrameShown || errorCard.visibility == View.VISIBLE || isFinishing) return@Runnable
		val stats = runCatching { current.stats().joinToString(" | ") { "${it.first}: ${it.second}" } }.getOrNull()
		Reports.send(prefs, "stuck", "${internalItemId}:${mode.name}:${engineKind.name}", mapOf(
			"item" to internalItemId,
			"title" to metadata?.title,
			"subtitle" to metadata?.subtitle,
			"mode" to mode.name,
			"engine" to engineKind.name,
			"buffering" to current.isBuffering,
			"playing" to current.isPlaying,
			"positionMs" to current.positionMs,
			"stats" to stats,
			"url" to if (::request.isInitialized) Reports.redact(request.uri.toString()) else null,
		))
	}

	private fun applySyncAndSpeed(target: PlayerEngine) {
		target.setSubtitleDelay(subtitleDelayMs)
		target.setAudioDelay(engineAudioDelayMs())
		if (speed != 1f) target.setSpeed(speed)
	}

	override fun onEngineStateChanged() {
		val current = engine ?: return
		val playing = current.isPlaying
		if (reporter?.started == true && lastReportedPaused == playing) {
			lastReportedPaused = !playing
			reportProgress(if (playing) "unpause" else "pause")
		}
		btnPlay.setImageResource(if (playing) R.drawable.ic_pl_pause else R.drawable.ic_pl_play)
		btnPlay.contentDescription = getString(if (playing) R.string.pause else R.string.play)
		if (btnPlay.isFocused) focusLabel.text = btnPlay.contentDescription
		if (playing && !current.isBuffering && loading.visibility == View.VISIBLE && !firstFrameShown) {
			// Audio-only streams never render a video frame.
			loading.visibility = View.GONE
			liveSucceeded()
		}
		if (playing) bumpHideTimer() else handler.removeCallbacks(hideControlsRunnable)
	}

	override fun onEngineTracksChanged() {
		translate.onTracks()
		refreshBadges()
	}

	override fun onEngineEnded() {
		handler.post { onPlaybackFinished() }
	}

	override fun onEngineError(message: String, canFallback: Boolean) {
		// Handle outside the engine's listener callback, since we may release that engine.
		val source = engine
		handler.post { if (engine === source) handleEngineError(message, canFallback) }
	}

	private fun handleEngineError(message: String, canFallback: Boolean) {
		if (isLive && liveSources.size > 1) {
			// Live TV with backup streams: the next one (VLC first for this one when the engine is Automatic).
			liveSourceFailed(message, canFallback)
			return
		}
		val position = engine?.positionMs?.takeIf { it > 0 }
			?: lastKnownPositionMs.takeIf { it > 0 }
			?: request.startPositionMs
		if (isInternal) {
			if (canFallback && mode.engine == PlayerMode.Engine.EXO && PlayerMode.VLC_DIRECT !in triedModes && !mode.isTranscode) {
				switchMode(PlayerMode.VLC_DIRECT)
				return
			}
			if (mode.isTranscode && message.contains("HTTP 400") && PlayerMode.EXO_DIRECT !in triedModes) {
				// The server refused to transcode it (a remembered player for this show, say): the original file.
				prefs.forgetPlayerMode(internalItemId, metadata?.seriesId)
				showToast("The server couldn’t convert it: playing the original file")
				switchMode(PlayerMode.EXO_DIRECT)
				return
			}
			showError(message, position)
			return
		}
		if (canFallback && engineKind == EngineKind.EXO && prefs.engineMode == Prefs.EngineMode.AUTO) {
			startEngine(EngineKind.VLC, position)
			showToast("Switched to the VLC engine")
			return
		}
		showError(message, position)
	}

	override fun onEngineVideoFrameRate(fps: Float) {
		if (prefs.matchFrameRate) DisplayModeHelper.matchFrameRate(this, fps)
	}

	override fun onEngineFirstFrame() {
		if (firstFrameShown) return
		liveSucceeded()
		firstFrameShown = true
		firstFrameAt = SystemClock.elapsedRealtime()
		engine?.let { reporter?.start(it.positionMs) }
		loading.visibility = View.GONE
		metadata?.let { loadingTitle.text = it.title }
		engine?.let { applySyncAndSpeed(it) }
		refreshBadges()
		autoTranslate()
		if (switching) {
			// Don't throw the controls (and focus) at the user after a switch.
			switching = false
			showToast("Now playing with ${mode.label}")
		} else {
			showControls(timeline)
		}
	}

	// Ticker ----------------------------------------------------------------------------------------

	private fun tick() {
		tickCount++
		val current = engine ?: return
		val position = current.positionMs
		val duration = current.durationMs
		if (position > 0) lastKnownPositionMs = position
		if (duration > 0) lastKnownDurationMs = duration

		if (firstFrameShown) {
			// While a new player is still opening it reports 0, which would make the bar jump.
			timeline.durationMs = duration
			timeline.positionMs = position
			timeline.bufferedMs = current.bufferedMs
		}
		elapsed.text = Formatters.time(position)
		remaining.text = if (duration > 0) "−" + Formatters.time(duration - position) else ""
		buffering.visibility =
			if (current.isBuffering && firstFrameShown && !scrubbing && errorCard.visibility != View.VISIBLE) View.VISIBLE else View.GONE

		if (controlsVisible) updateClock(position, duration)
		checkSegments(position)
		if (!lastEpisodeChecked && firstFrameShown && duration > 180_000L && position > 0 && duration - position in 1..70_000L) checkLastEpisode()
		if (tickCount % 2 == 0) sampleStutter(current)
		if (statsView.visibility == View.VISIBLE && tickCount % 2 == 0) updateStats()
		if (tickCount % 10 == 0) updateResult()
		if (isInternal) {
			if (reporter?.started == false && current.isPlaying) reporter?.start(position)
			if (tickCount % 20 == 0) reportProgress()
			val candidate = rememberCandidate
			if (candidate != null && current.isPlaying && prefs.rememberWorkingPlayer) {
				goodPlaybackMs += 500L
				if (goodPlaybackMs >= 180_000L) {
					val meta = metadata
					prefs.rememberPlayerMode(candidate.name, internalItemId, meta?.seriesId)
					rememberCandidate = null
					showToast("${candidate.label} works — I’ll use it for ${if (meta?.isEpisode == true) "this show" else "this video"}")
				}
			}
		}
	}

	private fun updateClock(position: Long, duration: Long) {
		val now = System.currentTimeMillis()
		clock.text = DateFormat.getTimeFormat(this).format(Date(now))
		if (duration > 0) {
			val left = ((duration - position) / speed).toLong().coerceAtLeast(0L)
			endsAt.text = "Ends at " + DateFormat.getTimeFormat(this).format(Date(now + left))
		} else {
			endsAt.text = ""
		}
	}

	// Skip intro / credits --------------------------------------------------------------------

	/** What is known now about where the intro and the credits are. */
	private fun updateSegments() {
		val meta = metadata ?: return
		segments = Skips.merge(Skips.fromChapters(meta.chapters, meta.runtimeMs), foundSegments, meta.segments.filter { Skips.isSkippable(it.type) })
		timeline.segmentsMs = segments.map { it.startMs to it.endMs }
	}

	/**
	 * Asks Li'Server where the intro and the credits of this episode are. It finds them by comparing the sound of the season's
	 * episodes; the first time that takes a moment, so it is asked again until it knows. Nothing is said when it can't.
	 */
	private fun findSkips() {
		skipsJob?.cancel()
		skipsJob = null
		skipsNote = null
		val meta = metadata ?: return
		val video = meta.filePath
		if (!meta.isEpisode || video.isNullOrBlank() || prefs.liServerUrl.isBlank()) return
		if (prefs.skipIntros == Skips.OFF && prefs.skipCredits == Skips.OFF) return
		val own = Skips.fromChapters(meta.chapters, meta.runtimeMs)
		if (own.any { it.type == Skips.INTRO } && own.any { it.type == Skips.OUTRO }) return
		skipsJob = lifecycleScope.launch {
			kotlinx.coroutines.delay(1_500L)
			val li = app.lumen.player.liserver.LiServerApi(prefs)
			val until = SystemClock.elapsedRealtime() + 300_000L
			var failures = 0
			while (metadata?.itemId == meta.itemId && SystemClock.elapsedRealtime() < until) {
				val answer = try {
					li.skips(video, meta.title)
				} catch (e: kotlinx.coroutines.CancellationException) {
					throw e
				} catch (e: Exception) {
					val refused = e as? app.lumen.player.liserver.LiServerException
					skipsNote = when {
						refused?.needsLogin == true -> "sign in to Li'Server to find the intro"
						refused?.code == 404 || refused?.code == 405 || refused?.code == 501 -> "Li'Server needs updating (1.9.0 or newer)"
						else -> e.message
					}
					if (refused?.code != app.lumen.player.liserver.LiServerException.CODE_NETWORK || ++failures > 3) return@launch
					null
				}
				if (metadata?.itemId != meta.itemId) return@launch
				if (answer != null) {
					val found = answer.segments.filter { Skips.isSkippable(it.type) }
					skipsNote = if (answer.working) "Li'Server is looking" else answer.why.ifBlank { if (found.isEmpty()) "none in this season" else null }
					if (found != foundSegments) {
						foundSegments = found
						updateSegments()
					}
					if (!answer.working) return@launch
				}
				kotlinx.coroutines.delay(2_500L)
			}
		}
	}

	/** The setting for this kind of segment. The end of a film is never skipped by itself. */
	private fun skipChoice(segment: Segment): Int = when {
		Skips.isIntro(segment.type) -> prefs.skipIntros
		prefs.skipCredits == Skips.AUTO && metadata?.isEpisode != true -> Skips.BUTTON
		else -> prefs.skipCredits
	}

	private fun skipSettings(b: PanelBuilder) {
		b.stepper("Skip intros", value = { Skips.CHOICES[prefs.skipIntros] }) { direction, _ ->
			prefs.skipIntros = (prefs.skipIntros + direction + 3) % 3
			if (skipsJob == null) findSkips()
		}
		b.stepper("Skip credits", value = { Skips.CHOICES[prefs.skipCredits] }) { direction, _ ->
			prefs.skipCredits = (prefs.skipCredits + direction + 3) % 3
			if (skipsJob == null) findSkips()
		}
	}

	private fun checkSegments(position: Long) {
		if (metadata == null) return
		if (panelType != null || scrubbing) {
			// Re-evaluate once the panel closes / the seek lands.
			activeSegment = null
			autoSkipAt = 0L
			hideSkip()
			return
		}
		val segment = segments.firstOrNull {
			position >= it.startMs && position < it.endMs - 1_000L && skipChoice(it) != Skips.OFF
		}
		if (segment != activeSegment) {
			activeSegment = segment
			autoSkipAt = 0L
			if (segment == null || segment in dismissedSegments) hideSkip() else showSkip(segment)
		}
		if (segment != null && segment !in dismissedSegments && segment !in autoSkipped && skipChoice(segment) == Skips.AUTO) skipByItself(segment)
	}

	/** An intro is skipped at once; the credits after a few seconds in which Back keeps them. */
	private fun skipByItself(segment: Segment) {
		val now = SystemClock.elapsedRealtime()
		if (!firstFrameShown || switching || now - firstFrameAt < 1_000L || engine?.isPlaying != true) return
		if (Skips.isIntro(segment.type)) {
			autoSkipped += segment
			hideSkip()
			seekEngine(segment.endMs)
			showToast(if (segment.type == "Recap") "Recap skipped" else "Intro skipped")
			return
		}
		// Nothing comes after the last episode: its credits stay, with the button.
		if (segmentRunsToEnd(segment) && isInternal && nextEpisodeId == null) return
		if (controlsVisible) {
			// You are doing something: wait until you're done.
			if (autoSkipAt != 0L) skipButton.text = skipLabel(segment)
			autoSkipAt = 0L
			return
		}
		if (autoSkipAt == 0L) autoSkipAt = now + CREDITS_COUNTDOWN_MS
		val left = autoSkipAt - now
		if (left <= 0L) {
			autoSkipped += segment
			onSkipClicked()
		} else {
			skipButton.text = "${skipLabel(segment)}  ·  ${(left + 999L) / 1_000L}"
		}
	}

	private fun segmentRunsToEnd(segment: Segment): Boolean {
		val duration = engine?.durationMs?.takeIf { it > 0 } ?: metadata?.runtimeMs ?: return false
		return segment.endMs >= duration - 20_000L
	}

	private fun skipLabel(segment: Segment): String = when (segment.type) {
		"Intro" -> "Skip intro"
		"Recap" -> "Skip recap"
		"Preview" -> "Skip preview"
		"Commercial" -> "Skip ad"
		else -> if (segmentRunsToEnd(segment) && metadata?.isEpisode == true && (!isInternal || nextEpisodeId != null)) "Next episode" else "Skip credits"
	}

	private fun showSkip(segment: Segment) {
		skipButton.text = skipLabel(segment)
		if (skipButton.visibility != View.VISIBLE) {
			skipButton.alpha = 0f
			skipButton.visibility = View.VISIBLE
			skipButton.animate().alpha(1f).setDuration(200L).start()
		}
		if (!controlsVisible && panelType == null) skipButton.requestFocus()
	}

	private fun hideSkip() {
		if (skipButton.visibility == View.VISIBLE) skipButton.visibility = View.GONE
	}

	private fun onSkipClicked() {
		val segment = activeSegment ?: return
		dismissedSegments += segment
		hideSkip()
		if (segment.type == "Outro" && segmentRunsToEnd(segment)) {
			val next = nextEpisodeId
			if (isInternal && next != null) {
				// The button said "Next episode": this one is watched, and the next one starts right away.
				engine?.pause()
				val duration = currentDurationForResult()
				reporter?.stop(if (duration > 0) duration else currentPositionForResult())
				reporter = null
				hideControls()
				playNext(next)
			} else if (isInternal) onPlaybackFinished() else finishWithResult(completed = true)
		} else {
			seekEngine(segment.endMs)
		}
	}

	// Keys --------------------------------------------------------------------------------------

	override fun dispatchKeyEvent(event: KeyEvent): Boolean {
		if (event.action == KeyEvent.ACTION_DOWN) bumpHideTimer()
		val code = event.keyCode

		if (errorCard.visibility == View.VISIBLE || promptCard.visibility == View.VISIBLE || upNext.visibility == View.VISIBLE) {
			return super.dispatchKeyEvent(event)
		}

		if (panelType != null) {
			// Keep focus inside the panel: swallow LEFT/RIGHT that no row consumed.
			val handled = super.dispatchKeyEvent(event)
			if (!handled && (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT)) return true
			return handled
		}

		if (event.action == KeyEvent.ACTION_DOWN) {
			when (code) {
				KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_HEADSETHOOK, KeyEvent.KEYCODE_SPACE -> {
					togglePlayPause()
					return true
				}
				KeyEvent.KEYCODE_MEDIA_PLAY -> {
					engine?.play()
					flashCenter(R.drawable.ic_pl_play)
					return true
				}
				KeyEvent.KEYCODE_MEDIA_PAUSE -> {
					engine?.pause()
					flashCenter(R.drawable.ic_pl_pause)
					showControls(btnPlay)
					return true
				}
				KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
					if (!controlsVisible || seekOnly) showSeekBar()
					seekBy(30_000L)
					return true
				}
				KeyEvent.KEYCODE_MEDIA_REWIND -> {
					if (!controlsVisible || seekOnly) showSeekBar()
					seekBy(-30_000L)
					return true
				}
				KeyEvent.KEYCODE_MEDIA_NEXT -> {
					jumpChapter(1)
					return true
				}
				KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
					jumpChapter(-1)
					return true
				}
				KeyEvent.KEYCODE_MEDIA_STOP -> {
					finishWithResult(completed = false)
					return true
				}
				KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> if (isLive) {
					tune(livePos + 1, quick = true)
					return true
				}
				KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> if (isLive) {
					tune(livePos - 1, quick = true)
					return true
				}
				KeyEvent.KEYCODE_CAPTIONS -> {
					openPanel(PanelType.SUBTITLES)
					return true
				}
				KeyEvent.KEYCODE_MENU -> {
					openPanel(PanelType.SETTINGS)
					return true
				}
				KeyEvent.KEYCODE_INFO -> {
					prefs.showStats = !prefs.showStats
					updateStats()
					return true
				}
			}

			if (controlsVisible && seekOnly) {
				// Only the timeline is up: OK / UP / DOWN bring up the buttons (OK also keeps the new spot).
				when (code) {
					KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
						if (scrubbing) commitScrub()
						showControls(btnPlay)
						return true
					}
					KeyEvent.KEYCODE_DPAD_UP -> {
						showControls(timeline)
						return true
					}
					KeyEvent.KEYCODE_DPAD_DOWN -> {
						showControls(btnPlay)
						return true
					}
				}
			}

			if (!controlsVisible) {
				when (code) {
					KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
						if (skipButton.visibility == View.VISIBLE && skipButton.isFocused) return super.dispatchKeyEvent(event)
						togglePlayPause()
						return true
					}
					KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
						if (isLive) {
							// Live TV: no seeking, just what's on.
							showChannelBanner()
							return true
						}
						// Just the timeline and the times, so you see the picture while you seek.
						showSeekBar()
						onScrub(if (code == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1, event.repeatCount)
						return true
					}
					KeyEvent.KEYCODE_DPAD_UP -> {
						if (isLive) {
							tune(livePos + 1, quick = true)
							return true
						}
						showControls(timeline)
						return true
					}
					KeyEvent.KEYCODE_DPAD_DOWN -> {
						if (isLive) {
							tune(livePos - 1, quick = true)
							return true
						}
						showControls(btnPlay)
						return true
					}
				}
			}
		}
		return super.dispatchKeyEvent(event)
	}

	// Live TV ------------------------------------------------------------------------------------

	private var liveQueue: List<app.lumen.player.livetv.LiveTv.Entry>? = null
	private var livePos = 0
	private var tuneJob: kotlinx.coroutines.Job? = null
	private val isLive: Boolean get() = liveQueue != null
	/** The stream of the channel now tuned is known (so "Try VLC" can use it). */
	private var liveStreamReady = false
	private var channelBanner: TextView? = null
	private val hideBanner = Runnable { channelBanner?.animate()?.alpha(0f)?.setDuration(250L)?.start() }

	/**
	 * The streams of the channel now tuned (the same channel from several lists), the one that played last time first.
	 * One that doesn't play — an error, or no picture in [LIVE_NO_PICTURE_MS] — makes way for the next.
	 */
	private var liveSources: List<app.lumen.player.livetv.LiveTv.Source> = emptyList()
	private var liveSourceIdx = 0
	/** The VLC try of this stream was made (Automatic engine, after ExoPlayer couldn't play it). */
	private var liveVlcTried = false
	/** The stream now tuned shows a picture (or plays sound). */
	private var liveOk = false
	private val liveNoPicture = Runnable {
		if (isLive && !liveOk && !isFinishing && errorCard.visibility != View.VISIBLE) liveSourceFailed("no picture", canFallback = false)
	}

	/** Switches to channel [index] (wrapping around). [quick]: zapping, so wait a moment for more presses. */
	private fun tune(index: Int, quick: Boolean) {
		val queue = liveQueue ?: return
		livePos = ((index % queue.size) + queue.size) % queue.size
		val entry = queue[livePos]
		prefs.liveLastChannel = entry.key
		titleView.text = entry.title
		loadingTitle.text = entry.title
		// Zapping ends trying the other streams of the last channel.
		handler.removeCallbacks(liveNoPicture)
		liveSources = emptyList()
		liveSourceIdx = 0
		liveOk = false
		showChannelBanner()
		liveStreamReady = false
		tuneJob?.cancel()
		tuneJob = lifecycleScope.launch {
			if (quick) kotlinx.coroutines.delay(400L)
			loading.visibility = View.VISIBLE
			errorCard.visibility = View.GONE
			if (!entry.source.startsWith("jf:")) {
				val all = entry.sources.ifEmpty { listOf(app.lumen.player.livetv.LiveTv.Source(entry.source, entry.headers)) }
				val good = if (all.size > 1) prefs.liveGoodSource(entry.key) else null
				liveSources = if (good != null) all.sortedBy { if (it.url == good) 0 else 1 } else all
				liveSourceIdx = 0
				playLiveSource()
				return@launch
			}
			var headers = entry.headers
			val address = run {
				val current = api.session()
				if (current == null) {
					showError("Sign in to Jellyfin to watch its channels.", 0L)
					return@launch
				}
				headers = headers + ("Authorization" to api.authorizationHeader(current.token))
				runCatching { api.liveStream(current, entry.source.removePrefix("jf:")) }.getOrElse {
					showError("The server couldn't start ${entry.title} (${it.message}).", 0L)
					return@launch
				}
			}
			request = PlayRequest(
				uri = Uri.parse(address),
				title = entry.title,
				startPositionMs = 0L,
				subtitles = emptyList(),
				headers = headers,
				fileName = null,
				callerPackage = null,
			)
			subtitlesForEngine = emptyList()
			liveStreamReady = true
			startEngine(if (prefs.livePlayer == 1) EngineKind.VLC else EngineKind.EXO, 0L)
		}
	}

	/** Plays stream [liveSourceIdx] of the channel now tuned, with the Live TV player you chose. */
	private fun playLiveSource() {
		val entry = liveQueue?.getOrNull(livePos) ?: return
		val source = liveSources.getOrNull(liveSourceIdx) ?: return
		liveVlcTried = false
		liveOk = false
		request = PlayRequest(
			uri = Uri.parse(source.url),
			title = entry.title,
			startPositionMs = 0L,
			subtitles = emptyList(),
			headers = source.headers,
			fileName = null,
			callerPackage = null,
		)
		subtitlesForEngine = emptyList()
		liveStreamReady = true
		if (liveSourceIdx > 0) showChannelBanner()
		startLiveEngine(if (prefs.livePlayer == 1) EngineKind.VLC else EngineKind.EXO)
	}

	private fun startLiveEngine(kind: EngineKind) {
		handler.removeCallbacks(liveNoPicture)
		if (liveSources.size > 1) handler.postDelayed(liveNoPicture, LIVE_NO_PICTURE_MS)
		startEngine(kind, 0L)
	}

	/**
	 * A stream of the channel didn't play: VLC on the same stream first (Automatic engine, ExoPlayer couldn't), then
	 * the next stream; when none plays, the error with what to do.
	 */
	private fun liveSourceFailed(message: String, canFallback: Boolean) {
		handler.removeCallbacks(liveNoPicture)
		if (canFallback && engineKind == EngineKind.EXO && prefs.engineMode == Prefs.EngineMode.AUTO && !liveVlcTried) {
			liveVlcTried = true
			startLiveEngine(EngineKind.VLC)
			return
		}
		liveSources.getOrNull(liveSourceIdx)?.let { app.lumen.player.livetv.LiveTv.report(this, it, false) }
		if (liveSourceIdx + 1 < liveSources.size) {
			liveSourceIdx++
			playLiveSource()
			return
		}
		val title = liveQueue?.getOrNull(livePos)?.title ?: "this channel"
		showError("None of the ${liveSources.size} streams of $title play right now ($message).", 0L)
	}

	/** The stream now tuned plays: remembered for this channel (tried first next time), and Li'Server hears it. */
	private fun liveSucceeded() {
		if (!isLive || liveOk) return
		liveOk = true
		handler.removeCallbacks(liveNoPicture)
		val entry = liveQueue?.getOrNull(livePos) ?: return
		val source = liveSources.getOrNull(liveSourceIdx) ?: return
		if (liveSources.size > 1) prefs.setLiveGoodSource(entry.key, source.url)
		app.lumen.player.livetv.LiveTv.report(this, source, true)
	}

	/** A few seconds of: channel, what's on now and next. */
	private fun showChannelBanner() {
		val queue = liveQueue ?: return
		val entry = queue[livePos]
		val banner = channelBanner ?: TextView(this).apply {
			background = ContextCompat.getDrawable(this@PlayerActivity, R.drawable.bg_hud)
			setTextColor(0xFFFFFFFF.toInt())
			setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
			setLineSpacing(0f, 1.25f)
			typeface = Ui.medium(this@PlayerActivity)
			setPadding(Ui.dp(this@PlayerActivity, 22), Ui.dp(this@PlayerActivity, 14), Ui.dp(this@PlayerActivity, 24), Ui.dp(this@PlayerActivity, 14))
			elevation = Ui.dp(this@PlayerActivity, 12).toFloat()
		}.also { created ->
			// The player's own screen (not the new text view) gets the banner, bottom left.
			val screen = this@PlayerActivity.findViewById<ViewGroup>(R.id.root) ?: window.decorView as ViewGroup
			screen.addView(created, FrameLayout.LayoutParams(
				ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, android.view.Gravity.BOTTOM or android.view.Gravity.START,
			).apply { setMargins(Ui.dp(this@PlayerActivity, 48), 0, Ui.dp(this@PlayerActivity, 48), Ui.dp(this@PlayerActivity, 44)) })
			channelBanner = created
		}
		val clock = DateFormat.getTimeFormat(this)
		val now = app.lumen.player.livetv.LiveTv.now(entry.key)
		val next = app.lumen.player.livetv.LiveTv.next(entry.key)
		banner.text = buildString {
			append(entry.title)
			if (now != null) append("\nNow   ${clock.format(Date(now.start))}–${clock.format(Date(now.end))}   ${now.title}")
			if (next != null) append("\nNext  ${clock.format(Date(next.start))}   ${next.title}")
			if (liveSources.size > 1 && liveSourceIdx > 0 && !liveOk) append("\nTrying another stream (${liveSourceIdx + 1}/${liveSources.size})…")
			append("\n▲ ▼  change channel  ·  ${livePos + 1} / ${queue.size}")
		}
		banner.alpha = 1f
		banner.visibility = View.VISIBLE
		handler.removeCallbacks(hideBanner)
		handler.postDelayed(hideBanner, 5_000L)
	}

	private fun handleBack() {
		when {
			upNext.visibility == View.VISIBLE -> finishWithResult(completed = true)
			promptCard.visibility == View.VISIBLE -> {
				hidePrompt()
				stutterSuppressedUntil = SystemClock.elapsedRealtime() + 120_000L
			}
			errorCard.visibility == View.VISIBLE -> finishWithResult(completed = false)
			panelType != null -> closePanel()
			scrubbing -> cancelScrub()
			controlsVisible -> hideControls()
			skipButton.visibility == View.VISIBLE && skipButton.isFocused -> {
				activeSegment?.let { dismissedSegments += it }
				hideSkip()
			}
			else -> finishWithResult(completed = false)
		}
	}

	// Controls ----------------------------------------------------------------------------------

	/** The rows under the timeline (the buttons). */
	private val buttonRows: List<View>
		get() = (1 until bottomBar.childCount).map { bottomBar.getChildAt(it) }

	/** Seeking: only the timeline and the times, no buttons and no title bar. */
	private fun showSeekBar() {
		if (controlsVisible && !seekOnly) {
			timeline.requestFocus()
			bumpHideTimer()
			return
		}
		seekOnly = true
		buttonRows.forEach { it.visibility = View.GONE }
		if (!controlsVisible) {
			controlsVisible = true
			bottomBar.animate().cancel()
			bottomBar.visibility = View.VISIBLE
			bottomBar.animate().alpha(1f).setDuration(150L).start()
			engine?.let { updateClock(it.positionMs, it.durationMs) }
		}
		timeline.requestFocus()
		bumpHideTimer()
	}

	private fun showControls(focus: View? = null) {
		if (seekOnly) {
			// From "only the timeline" to the full controls.
			seekOnly = false
			buttonRows.forEach { it.visibility = View.VISIBLE }
			topBar.animate().cancel()
			topBar.visibility = View.VISIBLE
			topBar.animate().alpha(1f).setDuration(180L).start()
			refreshBadges()
		} else {
			buttonRows.forEach { if (it.visibility != View.VISIBLE) it.visibility = View.VISIBLE }
		}
		if (!controlsVisible) {
			controlsVisible = true
			listOf(topBar, bottomBar).forEach { bar ->
				bar.animate().cancel()
				bar.visibility = View.VISIBLE
				bar.animate().alpha(1f).setDuration(180L).start()
			}
			engine?.let { updateClock(it.positionMs, it.durationMs) }
			refreshBadges()
		}
		when {
			focus != null -> focus.requestFocus()
			bottomBar.findFocus() == null -> timeline.requestFocus()
		}
		bumpHideTimer()
	}

	private fun hideControls() {
		if (!controlsVisible) return
		controlsVisible = false
		seekOnly = false
		cancelScrub()
		listOf(topBar, bottomBar).forEach { bar ->
			bar.animate().cancel()
			bar.animate().alpha(0f).setDuration(220L).withEndAction {
				if (!controlsVisible) bar.visibility = View.INVISIBLE
			}.start()
		}
		if (skipButton.visibility == View.VISIBLE) skipButton.requestFocus()
	}

	private fun bumpHideTimer() {
		handler.removeCallbacks(hideControlsRunnable)
		if (controlsVisible) handler.postDelayed(hideControlsRunnable, 5_000L)
	}

	private fun togglePlayPause() {
		val current = engine ?: return
		if (current.isPlaying) {
			current.pause()
			flashCenter(R.drawable.ic_pl_pause)
			showControls(btnPlay)
		} else {
			current.play()
			flashCenter(R.drawable.ic_pl_play)
			bumpHideTimer()
		}
	}

	private fun flashCenter(icon: Int) {
		centerIcon.setImageResource(icon)
		centerIcon.animate().cancel()
		centerIcon.alpha = 1f
		centerIcon.scaleX = 0.9f
		centerIcon.scaleY = 0.9f
		centerIcon.animate().alpha(0f).scaleX(1.2f).scaleY(1.2f).setStartDelay(250L).setDuration(450L).start()
	}

	private fun seekBy(deltaMs: Long) {
		val current = engine ?: return
		val duration = current.durationMs
		var target = current.positionMs + deltaMs
		target = if (duration > 0) target.coerceIn(0L, duration - 1_000L) else target.coerceAtLeast(0L)
		seekEngine(target)
		timeline.positionMs = target
		if (!controlsVisible) showControls(timeline)
	}

	private fun jumpChapter(direction: Int) {
		val chapters = metadata?.chapters.orEmpty()
		val current = engine ?: return
		val position = current.positionMs
		if (chapters.size < 2) {
			seekBy(direction * 60_000L)
			return
		}
		val target = if (direction > 0) {
			chapters.firstOrNull { it.startMs > position + 1_000L }?.startMs
		} else {
			chapters.lastOrNull { it.startMs < position - 3_000L }?.startMs ?: 0L
		} ?: return
		seekEngine(target)
		showControls(timeline)
	}

	// Scrubbing (TimelineView.Listener) ----------------------------------------------------------

	override fun onScrub(direction: Int, repeatCount: Int) {
		val current = engine ?: return
		val duration = current.durationMs
		if (duration <= 0) return
		if (!scrubbing) {
			scrubbing = true
			scrubTargetMs = current.positionMs
			trickplay?.reset()
		}
		val base = prefs.seekStepSec * 1000L
		val step = when {
			repeatCount < 4 -> base
			repeatCount < 12 -> base * 3
			repeatCount < 30 -> base * 6
			else -> base * 12
		}
		scrubTargetMs = (scrubTargetMs + direction * step).coerceIn(0L, (duration - 1_000L).coerceAtLeast(0L))
		timeline.scrubPositionMs = scrubTargetMs
		showPreview(scrubTargetMs)
		handler.removeCallbacks(commitScrubRunnable)
		handler.postDelayed(commitScrubRunnable, 1_100L)
	}

	override fun onScrubConfirm() {
		if (seekOnly) {
			if (scrubbing) commitScrub()
			showControls(btnPlay)
			return
		}
		if (scrubbing) commitScrub() else togglePlayPause()
	}

	private fun commitScrub() {
		if (!scrubbing) return
		handler.removeCallbacks(commitScrubRunnable)
		scrubbing = false
		seekEngine(scrubTargetMs)
		timeline.positionMs = scrubTargetMs
		timeline.scrubPositionMs = null
		handler.postDelayed({ reportProgress() }, 1_500L)
		preview.visibility = View.GONE
		bumpHideTimer()
	}

	private fun cancelScrub() {
		handler.removeCallbacks(commitScrubRunnable)
		if (!scrubbing) return
		scrubbing = false
		timeline.scrubPositionMs = null
		preview.visibility = View.GONE
	}

	private fun showPreview(positionMs: Long) {
		preview.visibility = View.VISIBLE
		previewTime.text = Formatters.time(positionMs)
		val chapter = metadata?.chapters?.lastOrNull { it.startMs <= positionMs }?.name
		if (!chapter.isNullOrBlank() && (metadata?.chapters?.size ?: 0) > 1) {
			previewChapter.text = chapter
			previewChapter.visibility = View.VISIBLE
		} else {
			previewChapter.visibility = View.GONE
		}
		val loader = trickplay
		if (loader != null) {
			previewImage.visibility = View.VISIBLE
			loader.load(positionMs) { bitmap ->
				if (scrubbing && bitmap != null) previewImage.setImageBitmap(bitmap)
			}
		} else {
			previewImage.visibility = View.GONE
		}
		positionPreview(positionMs)
	}

	private fun positionPreview(positionMs: Long) {
		if (preview.width == 0) {
			preview.post { positionPreview(positionMs) }
			return
		}
		val timelineLocation = IntArray(2)
		val rootLocation = IntArray(2)
		timeline.getLocationInWindow(timelineLocation)
		root.getLocationInWindow(rootLocation)
		val center = timelineLocation[0] - rootLocation[0] + timeline.xFor(positionMs)
		val margin = resources.getDimension(R.dimen.overscan_h)
		val maxX = (root.width - preview.width - margin).coerceAtLeast(margin)
		preview.translationX = (center - preview.width / 2f).coerceIn(margin, maxX)
		// Just above the line, whether the buttons show under it or not (seeking shows only the line).
		val timelineTop = timelineLocation[1] - rootLocation[1]
		val wantedBottom = timelineTop - resources.displayMetrics.density * 10f
		if (timeline.height > 0) {
			var ty = wantedBottom - preview.bottom
			// Never above the top of the screen.
			if (preview.top + ty < 0) ty = -preview.top.toFloat()
			preview.translationY = ty
		}
	}

	// Side panel --------------------------------------------------------------------------------

	private fun openPanel(type: PanelType) {
		if (engine == null) return
		if (panelType == null) panelReturnFocus = currentFocus
		panelType = type
		hideSkip()
		cancelScrub()
		if (controlsVisible) {
			// Hide the bars so the picture and subtitles stay visible while adjusting.
			controlsVisible = false
			listOf(topBar, bottomBar).forEach { bar ->
				bar.animate().cancel()
				bar.alpha = 0f
				bar.visibility = View.INVISIBLE
			}
		}
		setControlsFocusable(false)
		buildPanel(type)
		makeRoomForPanel(true)
		// Always ends fully on screen, also when it opens while it was still sliding away.
		panel.animate().cancel()
		if (panel.visibility != View.VISIBLE) {
			panel.visibility = View.VISIBLE
			panel.translationX = resources.getDimension(R.dimen.panel_width)
		}
		panel.bringToFront()
		if (panel.translationX != 0f) {
			panel.animate().translationX(0f).setDuration(220L).withEndAction { if (panelType != null) panel.translationX = 0f }.start()
		}
		panelScroll.scrollTo(0, 0)
		panelBuilder.initialFocus()?.requestFocus()
	}

	private fun closePanel(showBars: Boolean = true) {
		val type = panelType ?: return
		panelType = null
		makeRoomForPanel(false)
		panel.animate().cancel()
		panel.animate().translationX(resources.getDimension(R.dimen.panel_width)).setDuration(200L).withEndAction {
			if (panelType == null) panel.visibility = View.GONE
		}.start()
		setControlsFocusable(true)
		if (showBars) {
			val returnFocus = panelReturnFocus?.takeIf { isInside(it, bottomBar) && it.visibility == View.VISIBLE }
			showControls(returnFocus ?: buttonFor(type).takeIf { it.visibility == View.VISIBLE } ?: btnPlay)
		} else {
			// Park focus on the (hidden) timeline so the next key press behaves normally.
			timeline.requestFocus()
		}
		saveDelays()
	}

	/**
	 * VLC draws its picture and its subtitles on two video layers; on this TV they cover the side
	 * menu for some films (ExoPlayer's single layer doesn't). With VLC the picture moves to the left
	 * of the menu while it is open, so nothing of VLC's is under it.
	 */
	private fun makeRoomForPanel(open: Boolean) {
		val lp = videoContainer.layoutParams as? FrameLayout.LayoutParams ?: return
		val want = if (open && engineKind == EngineKind.VLC) resources.getDimensionPixelSize(R.dimen.panel_width) else 0
		if (lp.marginEnd == want && lp.rightMargin == want) return
		lp.marginEnd = want
		lp.rightMargin = want
		videoContainer.layoutParams = lp
	}

	private fun isInside(view: View, parent: ViewGroup): Boolean {
		var current: Any? = view
		while (current is View) {
			if (current === parent) return true
			current = current.parent
		}
		return false
	}

	private fun buttonFor(type: PanelType): View = findViewById(
		when (type) {
			PanelType.SUBTITLES -> R.id.btn_subtitles
			PanelType.AUDIO -> R.id.btn_audio
			PanelType.SYNC -> R.id.btn_sync
			PanelType.PLAYER -> R.id.btn_player
			PanelType.SETTINGS -> R.id.btn_settings
			PanelType.CHAPTERS -> R.id.btn_chapters
		}
	)

	private fun setControlsFocusable(focusable: Boolean) {
		val mode = if (focusable) ViewGroup.FOCUS_AFTER_DESCENDANTS else ViewGroup.FOCUS_BLOCK_DESCENDANTS
		topBar.descendantFocusability = mode
		bottomBar.descendantFocusability = mode
		skipButton.isFocusable = focusable
	}

	/** Rebuilds the open panel (e.g. after a track change), keeping focus on the same row. */
	private fun refreshPanel(delayMs: Long = 250L) {
		handler.postDelayed({
			val type = panelType ?: return@postDelayed
			val focusedIndex = panelList.indexOfChild(currentFocus)
			buildPanel(type)
			val target = panelList.getChildAt(focusedIndex)?.takeIf { it.isFocusable } ?: panelBuilder.initialFocus()
			target?.requestFocus()
		}, delayMs)
	}

	/**
	 * "English", "Swedish (Forced)"… instead of "Track 1", "Track 2": uses the language the player
	 * found, VLC's "[Swedish]" part, or what Jellyfin knows about the file's subtitles (same order).
	 */
	private fun readableNames(
		tracks: List<app.lumen.player.engine.TrackOption>,
		server: List<app.lumen.player.jellyfin.ServerSubtitle>,
		externals: List<ExternalSubtitle> = emptyList(),
	): List<app.lumen.player.engine.TrackOption> {
		val embedded = server.filter { !it.isExternal }
		// VLC calls everything "Track 1, 2, 3…": the video's own subtitles come first (same order as on the
		// server), then the subtitle files it was handed, in the order they were added.
		val firstFile = if (engineKind == EngineKind.VLC && externals.isNotEmpty() && tracks.size >= externals.size) tracks.size - externals.size else Int.MAX_VALUE
		var next = 0
		val seen = mutableMapOf<String, Int>()
		return tracks.mapIndexed { index, track ->
			val file = if (index >= firstFile) externals.getOrNull(index - firstFile) else null
			val external = file != null || track.detail.contains("External")
			val fromServer = if (!external) embedded.getOrNull(next++) else null
			val bracket = VLC_LANGUAGE.find(track.title)?.groupValues?.get(1)
			val generic = GENERIC_TRACK.matches(track.title.trim()) || GENERIC_VLC.matches(track.title.trim())
			var name = when {
				bracket != null && !GENERIC_TRACK.matches(bracket.trim()) -> if (bracket.length <= 3) Formatters.language(bracket) ?: bracket else bracket
				!generic -> track.title
				file != null -> fileName(file)
				fromServer != null -> Formatters.language(fromServer.language) ?: fromServer.title.substringBefore(" - ").ifBlank { fromServer.title }
				else -> track.title
			}
			val extras = listOfNotNull(
				"Forced".takeIf { (fromServer?.isForced == true || file?.forced == true) && !track.detail.contains("Forced") },
				(fromServer?.title ?: file?.name)?.let { SDH.find(it)?.value?.uppercase(java.util.Locale.US) },
				"auto-translated".takeIf { track.detail.contains(AutoTranslate.FILE_MARK) || file?.name?.contains(AutoTranslate.FILE_MARK) == true },
			)
			if (extras.isNotEmpty()) name += " (" + extras.joinToString(", ") + ")"
			// Two "English" tracks: number them so they can be told apart.
			val count = (seen[name] ?: 0) + 1
			seen[name] = count
			track.copy(title = if (count > 1) "$name $count" else name)
		}
	}

	/** A subtitle file's name: "Swedish · OpenSubtitles" for downloads, else its language. */
	private fun fileName(file: ExternalSubtitle): String {
		val given = file.name?.trim().orEmpty()
		if (given.contains(" · ")) return given
		return Formatters.language(file.language)
			?: given.substringBefore(" - ").takeIf { it.isNotBlank() && !GENERIC_TRACK.matches(it) }
			?: "Subtitles"
	}

	private fun buildPanel(type: PanelType) {
		val current = engine ?: return
		val b = panelBuilder
		b.clear()
		when (type) {
			PanelType.SUBTITLES -> {
				panelTitle.text = getString(R.string.subtitles)
				val tracks = readableNames(current.subtitleTracks(), metadata?.subtitles.orEmpty(), subtitlesForEngine)
				b.option("Off", selected = tracks.none { it.selected } && !translate.on) {
					leaveTranslation()
					current.selectSubtitleTrack(null)
					refreshPanel()
				}
				tracks.forEach { track ->
					b.option(track.title, track.detail.ifBlank { null }, track.selected && !translate.on, track.supported) {
						leaveTranslation()
						current.selectSubtitleTrack(track.id)
						refreshPanel()
					}
				}
				b.action("Download subtitles…", "OpenSubtitles · Addic7ed · your server") {
					closePanel(showBars = false)
					downloadSubtitles()
				}
				if (!isLive) translateRows(b)
				b.header("Timing")
				subtitleDelayStepper(b)
				b.action("Reset subtitle delay") {
					setSubtitleDelay(0L)
					refreshPanel(0L)
				}
				b.header("Appearance")
				subtitleAppearance(b)
			}

			PanelType.AUDIO -> {
				panelTitle.text = getString(R.string.audio)
				readableNames(current.audioTracks(), emptyList()).forEach { track ->
					b.option(track.title, track.detail.ifBlank { null }, track.selected, track.supported) {
						current.selectAudioTrack(track.id)
						refreshPanel()
					}
				}
				b.header("Timing")
				audioDelayStepper(b)
				b.action("Reset audio delay") {
					setAudioDelay(0L)
					refreshPanel(0L)
				}
				if (engineKind == EngineKind.EXO) {
					b.note("Dolby and DTS are sent to your receiver as bitstream when Android's Surround sound setting allows it; otherwise they are decoded to PCM.")
				}
			}

			PanelType.SYNC -> {
				panelTitle.text = "Sync"
				subtitleDelayStepper(b)
				audioDelayStepper(b)
				b.action("Reset both") {
					setSubtitleDelay(0L)
					setAudioDelay(0L)
					refreshPanel(0L)
				}
				b.note("Use ◀ ▶ to adjust in 50 ms steps; hold for bigger steps. Positive values make subtitles or audio come later." +
					(if (prefs.rememberDelays) " Offsets are remembered for this video." else "") +
					(if (engineKind == EngineKind.VLC && !mode.isTranscode && prefs.vlcAudioOffsetMs != 0)
						" VLC on this TV also moves the sound by ${Formatters.delay(prefs.vlcAudioOffsetMs.toLong())} (Settings › Player)." else ""))
			}

			PanelType.PLAYER -> {
				panelTitle.text = getString(R.string.player)
				availableModes().forEach { option ->
					val tried = option in triedModes && option != mode
					b.option(option.label, option.hint + if (tried) "  ·  tried" else "", option == mode) {
						if (option != mode) switchMode(option) else closePanel()
					}
				}
				b.header("Stutter")
				b.stepper("Ask to switch when it stutters", value = { listOf("Off", "Normal", "Sensitive")[prefs.stutterDetection.coerceIn(0, 2)] }) { d, _ ->
					prefs.stutterDetection = (prefs.stutterDetection + d + 3) % 3
				}
				if (isInternal) {
					val meta = metadata
					b.action(if (meta?.isEpisode == true) "Always use ${mode.label} for this show" else "Always use ${mode.label} for this video") {
						prefs.rememberPlayerMode(mode.name, internalItemId, meta?.seriesId)
						rememberCandidate = null
						showToast("Saved")
						closePanel()
					}
					b.action("Forget saved player") {
						prefs.forgetPlayerMode(internalItemId, meta?.seriesId)
						showToast("Back to your default player")
						closePanel()
					}
				}
				b.note("Direct plays the original file (best quality, HDR, surround passthrough). The Mbps options ask your server to convert the video to a lighter H.264 stream — use them when the file stutters over the network.")
			}

			PanelType.SETTINGS -> {
				panelTitle.text = getString(R.string.settings)
				b.stepper("Playback speed", value = { formatSpeed(speed) }) { direction, _ ->
					val index = (SPEEDS.indexOfFirst { it == speed }.takeIf { it >= 0 } ?: SPEEDS.indexOf(1f)) + direction
					speed = SPEEDS[index.coerceIn(0, SPEEDS.lastIndex)]
					engine?.setSpeed(speed)
				}
				b.stepper("Picture", value = { scaleMode.label }) { direction, _ ->
					val values = ScaleMode.entries
					scaleMode = values[(scaleMode.ordinal + direction + values.size) % values.size]
					prefs.pictureMode = scaleMode.name
					engine?.setScaleMode(scaleMode)
				}
				b.action("Player", mode.label) {
					openPanel(PanelType.PLAYER)
				}
				if (metadata?.isEpisode == true || segments.isNotEmpty()) skipSettings(b)
				b.toggle("Stats overlay", isOn = { prefs.showStats }) {
					prefs.showStats = it
					updateStats()
				}
				b.toggle("Match frame rate", "Switch the TV to the video's refresh rate", isOn = { prefs.matchFrameRate }) {
					prefs.matchFrameRate = it
					if (!it) DisplayModeHelper.reset(this)
				}
			}

			PanelType.CHAPTERS -> {
				panelTitle.text = getString(R.string.chapters)
				val chapters = metadata?.chapters.orEmpty()
				val position = current.positionMs
				val active = chapters.lastOrNull { it.startMs <= position }
				chapters.forEachIndexed { index, chapter ->
					b.option(chapter.name.ifBlank { "Chapter ${index + 1}" }, Formatters.time(chapter.startMs), chapter == active) {
						seekEngine(chapter.startMs)
						closePanel()
					}
				}
			}
		}
	}

	private fun subtitleDelayStepper(b: PanelBuilder) {
		b.stepper("Subtitle delay", value = { Formatters.delay(subtitleDelayMs) }) { direction, repeat ->
			setSubtitleDelay(subtitleDelayMs + direction * (if (repeat > 6) 250L else 50L))
		}
	}

	private fun audioDelayStepper(b: PanelBuilder) {
		b.stepper("Audio delay", value = { Formatters.delay(audioDelayMs) }) { direction, repeat ->
			setAudioDelay(audioDelayMs + direction * (if (repeat > 6) 250L else 25L))
		}
	}

	private fun subtitleAppearance(b: PanelBuilder) {
		val current = engine ?: return
		b.stepper("Size", value = { "${(prefs.subtitleScale * 100).roundToInt()}%" }) { direction, _ ->
			prefs.subtitleScale = ((prefs.subtitleScale * 20).roundToInt() + direction).coerceIn(10, 50) / 20f
			current.applySubtitleStyle()
			translate.applyStyle()
		}
		b.stepper("Position", value = { "${(prefs.subtitleBottom * 100).roundToInt()}%" }) { direction, _ ->
			prefs.subtitleBottom = ((prefs.subtitleBottom * 50).roundToInt() + direction).coerceIn(0, 20) / 50f
			current.applySubtitleStyle()
			translate.applyStyle()
		}
		b.stepper("Style", value = { SUBTITLE_STYLES[prefs.subtitleStyle.coerceIn(0, 2)] }) { direction, _ ->
			prefs.subtitleStyle = (prefs.subtitleStyle + direction + 3) % 3
			current.applySubtitleStyle()
			translate.applyStyle()
		}
		b.stepper("Colour", value = { if (prefs.subtitleColor == 1) "Yellow" else "White" }) { _, _ ->
			prefs.subtitleColor = if (prefs.subtitleColor == 1) 0 else 1
			current.applySubtitleStyle()
			translate.applyStyle()
		}
		if (engineKind == EngineKind.VLC) b.note("VLC applies appearance changes the next time it starts.")
		else if (prefs.useLibass) b.note("Styled ASS/SSA subtitles keep their own look (rendered by libass).")
	}

	private fun setSubtitleDelay(ms: Long) {
		subtitleDelayMs = ms.coerceIn(-600_000L, 600_000L)
		engine?.setSubtitleDelay(subtitleDelayMs)
	}

	private fun setAudioDelay(ms: Long) {
		audioDelayMs = ms.coerceIn(-10_000L, 10_000L)
		engine?.setAudioDelay(engineAudioDelayMs())
	}

	private fun saveDelays() {
		if (::request.isInitialized && prefs.rememberDelays) {
			prefs.saveDelays(request.itemKey, subtitleDelayMs, audioDelayMs)
		}
	}

	// Info overlays ------------------------------------------------------------------------------

	private fun refreshBadges() {
		val items = engine?.badges()?.items.orEmpty()
		badges.removeAllViews()
		val density = resources.displayMetrics.density
		items.forEach { label ->
			val view = TextView(this).apply {
				text = label
				setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
				typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
				setTextColor(Ui.color(this@PlayerActivity, R.attr.lumenText))
				background = ContextCompat.getDrawable(this@PlayerActivity, R.drawable.bg_tag)
				setPadding((8 * density).toInt(), (3 * density).toInt(), (8 * density).toInt(), (3 * density).toInt())
			}
			val params = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
			params.marginEnd = (8 * density).toInt()
			badges.addView(view, params)
		}
	}

	private fun updateStats() {
		if (!prefs.showStats) {
			statsView.visibility = View.GONE
			return
		}
		val current = engine ?: return
		val lines = current.stats().toMutableList()
		lines += "Sync" to "subs ${Formatters.delay(subtitleDelayMs)} · audio ${Formatters.delay(audioDelayMs)}"
		currentDisplayLine()?.let { lines += "Display" to it }
		metadata?.let { lines += "Jellyfin" to "linked · ${it.chapters.size} chapters · ${it.segments.size} segments" }
		val skips = segments.map { "${it.type} ${Formatters.time(it.startMs)}–${Formatters.time(it.endMs)}" } + listOfNotNull(skipsNote)
		if (skips.isNotEmpty()) lines += "Skip" to skips.joinToString(" · ")
		val sensitivity = listOf("off", "normal", "sensitive")[prefs.stutterDetection.coerceIn(0, 2)]
		lines += "Stutter" to "$sensitivity · ${stutter.lastSummary.ifBlank { "measuring…" }}"
		statsView.text = lines.joinToString("\n") { (key, value) -> key.padEnd(14) + value }
		statsView.visibility = View.VISIBLE
	}

	@Suppress("DEPRECATION")
	private fun currentDisplayLine(): String? {
		val display = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display else windowManager.defaultDisplay
		val mode = display?.mode ?: return null
		return "${mode.physicalWidth}×${mode.physicalHeight} @ ${"%.3f".format(java.util.Locale.US, mode.refreshRate)} Hz"
	}

	private fun showToast(message: String) {
		toastView.text = message
		toastView.animate().cancel()
		toastView.animate().alpha(1f).setDuration(200L).start()
		handler.removeCallbacks(hideToastRunnable)
		handler.postDelayed(hideToastRunnable, 3_000L)
	}

	private fun showError(message: String, positionMs: Long) {
		if (!isLive) {
			val meta = metadata
			val streamUrl = if (::request.isInitialized) request.uri.toString() else null
			Reports.send(prefs, "playback-error", "${internalItemId ?: streamUrl?.let { Reports.redact(it) }}:${mode.name}:${engineKind.name}", mapOf(
				"message" to message,
				"item" to internalItemId,
				"title" to meta?.title,
				"subtitle" to meta?.subtitle,
				"type" to meta?.type,
				"container" to meta?.container,
				"mode" to mode.name,
				"engine" to engineKind.name,
				"tried" to triedModes.joinToString { it.name },
				"positionMs" to positionMs,
				"url" to streamUrl?.let { Reports.redact(it) },
			))
		}
		loading.visibility = View.GONE
		buffering.visibility = View.GONE
		if (panelType != null) closePanel()
		hideControls()
		hideSkip()
		errorMessage.text = message
		errorActions.removeAllViews()
		val other = if (engineKind == EngineKind.EXO) EngineKind.VLC else EngineKind.EXO
		if (isLive) {
			// Live TV: try the channel again (or with the other player), or go on to the next one.
			val again = addErrorAction("Try again") { tune(livePos, quick = false) }
			if (liveStreamReady) addErrorAction(if (other == EngineKind.VLC) "Try VLC" else "Try ExoPlayer") { startEngine(other, 0L) }
			addErrorAction("Next channel") { tune(livePos + 1, quick = false) }
			addErrorAction("Close") { finishWithResult(completed = false) }
			errorCard.visibility = View.VISIBLE
			again.requestFocus()
			return
		}
		val otherAction = if (isInternal) {
			val alternative = PlayerMode.suggestions(mode, networkProblem = false, tried = triedModes + mode, canTranscode = true).firstOrNull()
				?: PlayerMode.EXO_10
			addErrorAction("Try ${alternative.label}") { switchMode(alternative) }
		} else {
			addErrorAction(if (other == EngineKind.VLC) "Try VLC engine" else "Try ExoPlayer") {
				startEngine(other, positionMs)
			}
		}
		addErrorAction("Retry") {
			if (isInternal) lifecycleScope.launch { startMode(mode, positionMs) } else startEngine(engineKind, positionMs)
		}
		addErrorAction("Close") { finishWithResult(completed = false) }
		errorCard.visibility = View.VISIBLE
		otherAction.requestFocus()
	}

	private fun addErrorAction(label: String, onClick: () -> Unit): View {
		val view = LayoutInflater.from(this).inflate(R.layout.item_pill, errorActions, false) as TextView
		view.text = label
		view.setOnClickListener { onClick() }
		errorActions.addView(view)
		return view
	}

	// Result back to Jellyfin -----------------------------------------------------------------

	private fun currentPositionForResult(): Long =
		engine?.positionMs?.takeIf { it > 0 } ?: lastKnownPositionMs.takeIf { it > 0 }
			?: if (::request.isInitialized) request.startPositionMs else 0L

	private fun currentDurationForResult(): Long =
		engine?.durationMs?.takeIf { it > 0 } ?: lastKnownDurationMs

	private fun updateResult() {
		setResult(RESULT_OK, IntentParser.buildResult(currentPositionForResult(), currentDurationForResult(), completed))
	}

	private fun finishWithResult(completed: Boolean) {
		if (finishing) return
		finishing = true
		if (completed) this.completed = true
		updateResult()
		saveDelays()
		upNextJob?.cancel()
		reporter?.stop(if (this.completed) currentDurationForResult().takeIf { it > 0 } ?: currentPositionForResult() else currentPositionForResult())
		reporter = null
		engine?.pause()
		finish()
	}

	private fun formatSpeed(value: Float): String =
		if (value % 1f == 0f) "${value.toInt()}×" else "${value}×"

}
