package dev.alder

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextClock
import org.json.JSONArray
import java.util.Locale

// Finds the sources for one video. Normally it picks one and hands the player a short list to fall back on, so Play
// is one click; with "pick" (held OK on Play, or after three sources failed) it lists them all.
internal fun readyStreams(answers: Array<List<Stream>?>, allowGaps: Boolean): List<Stream> =
    (if (allowGaps) answers.asList() else answers.takeWhile { it != null }).flatMap { it.orEmpty() }

class StreamsActivity : Screen() {
    override val staysUprightOnPhone: Boolean get() = false

    private val pick by lazy { intent.getBooleanExtra("pick", false) || Settings.alwaysList(this) }

    private lateinit var art: ImageView
    private val upright by lazy { Handheld.narrow(this) }
    private lateinit var addonText: android.widget.TextView
    private val asAddonWrites by lazy { Settings.addonText(this) }
    override val backdrop get() = art
    // Audio language chips above the list: All, then each language the sources name. A pick lasts while the page is open.
    private lateinit var languageStrip: HorizontalScrollView
    private var audio: String? = null
    private var audioOpened = false // the first list opens on the profile's language (Dubbed releases: My language first)
    private var stopped = false
    // Every playable source this page resolved, so tapping one row still hands the player the full set (all dubs,
    // the quality ladder) rather than a single source — the Audio tab's language list is built from what it receives.
    private var playableStreams: List<Stream> = emptyList()

    override fun onStart() {
        super.onStart()
        stopped = false
    }

    override fun onStop() {
        stopped = true
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val key = authKey ?: return finish()
        val type = intent.getStringExtra("type") ?: "movie"
        val videoId = intent.getStringExtra("videoId")!!
        val languages = StreamsResolver.automaticLanguages(this, intent.getStringExtra("id"))
        if (!pick && languages.isNotEmpty()) {
            // The ordered retry queue stays in the player so large add-on lists never go through an Intent.
            startActivity(Intent(this, PlayerActivity::class.java).putExtras(intent).apply { removeExtra("sources") })
            return finish()
        }
        val name = intent.getStringExtra("name") ?: ""
        val episode = intent.getStringExtra("episode") ?: intent.getStringExtra("label")?.removePrefix(name)?.trim(' ', '·')
        val where = episode?.split("·")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val logo = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_START }
        val fallback = text(name, SERIF_NAME, serif = true).onArt().apply {
            gravity = Gravity.CENTER_VERTICAL; maxLines = 2; ellipsize = TextUtils.TruncateAt.END
        }
        val brand = FrameLayout(this).apply {
            addView(fallback, FrameLayout.LayoutParams(-1, -1))
            addView(logo, FrameLayout.LayoutParams(-1, -1))
        }
        Images.load(intent.getStringExtra("logo") ?: Images.logoFor(intent.getStringExtra("id").orEmpty()),
            logo, dp(200), failed = { logo.visibility = View.GONE }) { fallback.visibility = View.GONE }
        val episodeInfo = column(Gravity.START).apply {
            addView(text(listOfNotNull(where.firstOrNull(), intent.getStringExtra("runtime"))
                .joinToString(" · "), SMALL, bold = true, color = TEXT_2).onArt())
            // The mock's 23 sp: the screen title's size crowded the count.
            addView(text(where.drop(1).joinToString(" · ").ifBlank { name }, NAME_SIZE, serif = true).onArt().apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
            }, wrap().apply { topMargin = dp(2) })
        }
        val count = text("", SMALL, color = TEXT_3).onArt().apply { gravity = Gravity.END }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(brand, LinearLayout.LayoutParams(dp(100), dp(40)).apply { marginEnd = dp(16) })
            addView(episodeInfo, LinearLayout.LayoutParams(0, -2, 1f))
            addView(count, LinearLayout.LayoutParams(dp(90), -2))
        }
        val cols = LinearLayout(this).apply {
            setPadding(dp(12), dp(8), dp(12), dp(4))
            addView(caps(R.string.streams_quality, TEXT_3).apply { maxLines = 1 }, LinearLayout.LayoutParams(dp(QUALITY_W), -2))
            addView(caps(R.string.streams_release, TEXT_3), LinearLayout.LayoutParams(0, -2, 1f))
            addView(caps(R.string.streams_size, TEXT_3).apply { gravity = Gravity.END }, LinearLayout.LayoutParams(dp(72), -2))
        }
        languageStrip = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false; clipChildren = false; clipToPadding = false; visibility = View.GONE
            // The language chips run past the edge on a phone: fade them there so it is clear they scroll.
            if (Handheld.isHandheld(this@StreamsActivity)) { isHorizontalFadingEdgeEnabled = true; setFadingEdgeLength(dp(28)) }
        }
        val rows = column(Gravity.START)
        val playbackMessage = intent.getStringExtra("message")
        val status = text(playbackMessage ?: getString(R.string.finding_sources), BODY, color = TEXT_2).onArt()
        rows.addView(status, LinearLayout.LayoutParams(-1, -2).apply { marginStart = dp(12); topMargin = dp(12) })
        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            // The row past the panel's foot fades out above the help line instead of being cut by it.
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(32))
            clipToPadding = false
            setPadding(dp(2), dp(2), dp(2), dp(2))
            addView(rows)
        }
        // The focused source as its add-on wrote it: whatever the row's columns leave out is still here.
        addonText = text("", SMALL, color = TEXT_3).onArt().apply {
            maxLines = 2; ellipsize = TextUtils.TruncateAt.END
            if (asAddonWrites) visibility = View.GONE // each row says it already
        }
        val help = LinearLayout(this).apply {
            if (upright) visibility = View.GONE // the remote's OK hint means nothing upright
            gravity = Gravity.CENTER_VERTICAL
            addView(text("OK", 9f, bold = true, color = BASE).apply {
                background = rounded(TUNGSTEN, 3); includeFontPadding = false; setPadding(dp(4), dp(1), dp(4), dp(1))
            })
            val preset = presetName()
            val line = getString(R.string.streams_help, preset)
            addView(text("", SMALL, color = TEXT_2).onArt().apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END
                // The preset in full-strength bold, as the mock reads it.
                text = android.text.SpannableString(line).apply {
                    val at = line.lastIndexOf(preset)
                    setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), at, at + preset.length, 0)
                    setSpan(android.text.style.ForegroundColorSpan(TEXT), at, at + preset.length, 0)
                }
            })
        }
        art = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; alpha = 0f }
        val still = intent.getStringExtra("still")
        val backArt = intent.getStringExtra("background") ?: intent.getStringExtra("poster")
        val blurStill = intent.getBooleanExtra("blurStill", false)
        Images.load(still ?: backArt, art, resources.displayMetrics.widthPixels, orElse = backArt.takeIf { still != null },
            look = if (blurStill && still != null) Images.blurred else null) {
            art.enter().alpha(1f).start()
            refrost()
        }
        setContentView(FrameLayout(this).apply {
            setBackgroundColor(BASE)
            addView(art, FrameLayout.LayoutParams(-1, -1))
            addView(View(context).apply {
                background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(0xB30E0C0A.toInt(), 0x730E0C0A, 0x590E0C0A))
            }, FrameLayout.LayoutParams(-1, -1))
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                background = glassOver(this, 14, 0.18f)
                addView(header, LinearLayout.LayoutParams(-1, dp(58)))
                addView(View(context).apply { setBackgroundColor(GLASS_EDGE) }, LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(6) })
                addView(languageStrip, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
                addView(cols, LinearLayout.LayoutParams(-1, -2))
                addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
                addView(addonText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6); marginStart = dp(12); marginEnd = dp(12) })
                addView(help, LinearLayout.LayoutParams(-1, dp(34)))
            }, if (upright) FrameLayout.LayoutParams(-1, -1).apply { setMargins(dp(PAD), dp(58), dp(PAD), dp(16)) }
            else FrameLayout.LayoutParams(resources.displayMetrics.widthPixels * (if (asAddonWrites) 80 else 62) / 100, -1).apply {
                setMargins(dp(PAD), dp(27), 0, dp(27))
            })
            if (!upright) addView(TextClock(this@StreamsActivity).apply {
                format12Hour = "h:mm a"; format24Hour = "HH:mm"
                textSize = SMALL; setTextColor(TEXT_2)
                if (Handheld.isHandheld(this@StreamsActivity)) visibility = View.GONE // the phone's status bar has the time
            }, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.END).apply {
                topMargin = dp(36); rightMargin = dp(PAD)
            })
        })
        val tv = Device.of(this)

        val lenders = Profiles.streamLenders(this)
        var lenderFailure: Failure? = null
        // Asks every add-on again (a fixed connection, or an add-on set up again on the phone); a source found plays.
        fun tryAgain(focus: Boolean = true) {
            val again = pill(R.string.action_try_again).apply { setOnClickListener { recreate() } }
            rows.addView(again, wrap().apply { marginStart = dp(12); topMargin = dp(16); bottomMargin = dp(12) })
            if (focus) again.requestFocus()
        }
        background({
            fun isStreamImdb(a: Addon) = a.id == "org.local.streamimdb" ||
                a.name.contains("streamimdb", true) || a.transportUrl.contains("thehouseofthemaster", true)
            val userAddons = Stremio.addons(key)
            val own = (userAddons.filter { isStreamImdb(it) } + listOf(HouseAddon()) +
                userAddons.filterNot { isStreamImdb(it) } + MovieboxAddon()).filter { it.providesStreams }
            val lentAnswers = lenders.map { lender ->
                runCatching { (Stremio.savedAddons(lender.authKey) ?: Stremio.addons(lender.authKey)).filter { it.shareable } }
            }
            lenderFailure = lentAnswers.firstNotNullOfOrNull { it.exceptionOrNull() }?.let(::failureOf)
            val lent = lentAnswers.flatMap { it.getOrDefault(emptyList()) }
            // Whether any stream add-on is installed besides Stremio's own (Local Files has a stream resource): if so, none
            // of them knows this kind of title.
            StreamsResolver.mergeStreamAddons(own, lent, type, videoId) to
                (own.any { !it.official } || lent.isNotEmpty())
        }) { result ->
            val (addons, anyStreams) = result.getOrElse {
                status.text = failureMessage(R.string.streams_load_failed, failureOf(it), source = "Stremio", advice = false)
                return@background tryAgain()
            }
            if (addons.isEmpty()) {
                // A shared profile's add-ons that couldn't be read: say that, not "no add-ons".
                status.text = lenderFailure?.let { failureMessage(R.string.streams_load_failed, it, source = "Stremio", advice = false) }
                    ?: bt(if (anyStreams) R.string.streams_none_for_kind else R.string.streams_no_addons)
                return@background tryAgain()
            }
            val answers = arrayOfNulls<List<Stream>>(addons.size)
            // Why an add-on gave nothing to play, so an empty list can say so instead of blaming the TV.
            val failures = arrayOfNulls<Throwable>(addons.size)
            val torrents = IntArray(addons.size)
            val links = IntArray(addons.size)
            var started = false
            var listed = false
            var waitingForEarlier = false
            var providers = emptyMap<Stream, String>()
            var eligible = emptyList<Stream>()
            var ordered = emptyList<Stream>()
            /** The list in the chosen audio language; Best match is the first within Settings' limits that's in it. */
            fun drawRows(focusList: Boolean) {
                val shown = audio?.let { lang -> ordered.filter { speaks(it, lang) } } ?: ordered
                count.text = plural(R.plurals.streams_count, shown.size)
                rows.removeAllViews()
                val message = playbackMessage ?: getString(R.string.streams_no_preferred_audio).takeIf {
                    languages.isNotEmpty() && ordered.isNotEmpty() &&
                        eligible.none { stream -> languages.any { StreamsResolver.matchesAutomaticLanguage(stream, it) } }
                }
                message?.let {
                    rows.addView(text(it, SMALL, color = TEXT_2).onArt().apply { setPadding(dp(12), 0, 0, dp(8)) })
                }
                cols.visibility = if (shown.isEmpty()) View.GONE else View.VISIBLE
                val names = addons.map { it.name }
                // Torrents count only for add-ons that gave nothing playable: "found only torrents" must be true.
                val torrents = IntArray(addons.size) { i ->
                    if (answers[i].orEmpty().any { it.isVideo && it.playableOn(tv) }) 0 else torrents[i]
                }
                val reasons = if (shown.isEmpty()) {
                    rows.addView(text(R.string.streams_none_playable, BODY, color = TEXT_2).onArt().apply {
                        setPadding(dp(12), dp(12), 0, 0)
                    })
                    val unplayable = answers.sumOf { a -> a.orEmpty().count { it.isVideo && !it.playableOn(tv) } }
                    noSourceReasons(names, failures, torrents, links, unplayable, sourceWords)
                } else {
                    val best = eligible.firstOrNull { it in shown }
                    shown.forEach { stream -> rows.addView(streamRow(stream, providers[stream].orEmpty(), stream === best),
                        LinearLayout.LayoutParams(-1, if (asAddonWrites) -2 else dp(ROW_H)).apply { bottomMargin = dp(2) }) }
                    // Other add-ons can still give nothing (torrents without a debrid service, a refused key): say so
                    // under the list, or the viewer only sees that those add-ons are missing.
                    hiddenSourceReasons(names, failures, torrents, sourceWords)
                }
                reasons.forEach { line ->
                    rows.addView(text(line, SMALL, color = TEXT_2).onArt().apply { setPadding(dp(12), dp(8), dp(12), 0) },
                        LinearLayout.LayoutParams(-1, -2))
                }
                // The first add-on a phone can fix: it found only torrents (no debrid service yet) or refused its key.
                addons.indices.firstOrNull { i ->
                    addons[i].configureUrl != null && (failures[i]?.let(::refusedKey) ?: (torrents[i] > 0))
                }?.let { i -> setupCode(addons[i], torrentsOnly = failures[i] == null)?.let { rows.addView(it, LinearLayout.LayoutParams(-1, -2)) } }
                if (shown.isEmpty()) tryAgain(focusList)
                else if (focusList) rows.getChildAt(if (message == null) 0 else 1).requestFocus()
            }
            fun showList() {
                listed = true
                val available = addons.flatMapIndexed { i, addon -> answers[i].orEmpty()
                    .filter { it.isVideo && it.playableOn(tv) }.map { it to addon.name } }
                providers = available.toMap()
                val ranked = rank(available.map { it.first }, videoId)
                eligible = ranked.filter(::wanted)
                playableStreams = eligible
                ordered = eligible + ranked.filterNot(::wanted)
                showLanguages(ordered) { drawRows(focusList = false) }
                drawRows(focusList = true)
            }

            // Keep add-on order when earlier ones answer promptly; after 800 ms, a playable later answer can start.
            fun tryStart(allowGaps: Boolean = false) {
                if (started || pick || listed || stopped || isFinishing || isDestroyed) return
                val ready = readyStreams(answers, allowGaps)
                val best = rank(ready.filter { it.isVideo && it.playableOn(tv) && wanted(it) }, videoId)
                if (best.isEmpty() && answers.any { it == null }) return
                if (best.isEmpty()) return showList()
                started = true
                // Every built-in source, so the player can downshift within a dub and switch between dubs in the Audio tab;
                // other add-ons keep the top few. The ranked order is preserved.
                val source = internalSourceName(this)
                val keep = (best.filter { it.title == source } + best.filter { it.title != source }.take(TRY)).toMutableSet()
                // Carry one source per language (and the untagged/"Original" group) so the player's Audio tab lists
                // every dub this page shows, not just those within the TRY cap.
                fun langKeys(s: Stream): Set<String> = s.audioLanguages.ifEmpty { setOf("") }.toSet()
                val covered = keep.flatMap { langKeys(it) }.toMutableSet()
                for (s in best) {
                    val keys = langKeys(s)
                    if (keys.any { it !in covered } && keep.add(s)) covered.addAll(keys)
                }
                launchPlayer(JSONArray(best.filter { it in keep }.map { it.toJson() }).toString())
                finish()
            }

            addons.forEachIndexed { i, addon ->
                background({ addon.streams(type, videoId, allowTorrents = supportsTorrentPlayback) }) { streams ->
                    streams.exceptionOrNull()?.let { e ->
                        failures[i] = e
                        android.util.Log.w("Alder", "streams from ${addon.name} failed", e)
                    }
                    torrents[i] = streams.getOrNull()?.torrents ?: 0
                    links[i] = streams.getOrNull()?.links ?: 0
                    answers[i] = streams.getOrNull()?.playable.orEmpty()
                    if (answers.all { it != null }) {
                        if (pick || listed) showList() else tryStart()
                    } else if (!pick) {
                        tryStart()
                        if (!started && !waitingForEarlier && readyStreams(answers, true).any { it.isVideo && it.playableOn(tv) && wanted(it) }) {
                            waitingForEarlier = true
                            main.postDelayed({ tryStart(allowGaps = true) }, 800)
                        }
                    }
                }
            }
        }
    }

    /**
     * All, then each audio language the sources name, the profile's audio language and English first; hidden when the
     * sources name only one. Sources that name no language count as English, as most English releases name none.
     */
    private fun showLanguages(streams: List<Stream>, redraw: () -> Unit) {
        val hasEnglish = streams.any { it.audioLanguages.isEmpty() || it.multiAudio }
        val mine = Languages.base(Settings.preferredAudio(this, intent.getStringExtra("id")))
        val codes = (streams.flatMap { it.audioLanguages } + listOfNotNull("en".takeIf { hasEnglish })).distinct()
            .sortedWith(compareBy({ it != mine }, { it != "en" }, ::languageName))
        if (!audioOpened) {
            audioOpened = true
            if (Settings.dub(this) == "mine" && mine in codes) audio = mine
        }
        if (audio !in codes) audio = null
        languageStrip.removeAllViews()
        if (codes.size < 2) { languageStrip.visibility = View.GONE; audio = null; return }
        val line = LinearLayout(this).apply { clipChildren = false; setPadding(dp(2), dp(2), dp(2), dp(2)) }
        val chips = mutableMapOf<String?, android.widget.TextView>()
        fun label(code: String?) = code?.let(::languageName) ?: getString(R.string.streams_all_languages)
        (listOf<String?>(null) + codes).forEach { code ->
            val control = chip(label(code), code == audio).apply {
                setOnClickListener {
                    audio = code
                    chips.forEach { (value, chip) -> chip.select(label(value), value == code) }
                    redraw()
                }
            }
            chips[code] = control
            line.addView(control, LinearLayout.LayoutParams(-2, dp(CHIP_H)).apply { if (line.childCount > 0) marginStart = dp(6) })
        }
        languageStrip.addView(line)
        languageStrip.visibility = View.VISIBLE
    }

    /** In [language] by its names: it names that language, or it's multi/dual audio without naming a different one, or (English) it names none. */
    private fun speaks(s: Stream, language: String) = streamSpeaks(s, language)

    /**
     * The audio a source names, the profile's language first: "Dutch", "Dutch + English", "Dutch +3". None for a source
     * that names only English or nothing, as most English releases do.
     */
    private fun spokenTag(s: Stream): String? = streamSpokenTag(s, Settings.audioLanguage(this))

    /**
     * A QR code for [addon]'s settings page, to set it up on a phone: a debrid service when it found [torrentsOnly], a new
     * key when it refused this one. It opens a fresh setup (see [Addon.configureUrl]); null if the address is too long
     * for a code.
     */
    private fun setupCode(addon: Addon, torrentsOnly: Boolean): View? {
        val page = addon.configureUrl ?: return null
        val code = runCatching { qrBitmap(page, dp(112)) }.getOrNull() ?: return null
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(14), dp(12), 0)
            addView(ImageView(context).apply {
                setImageBitmap(code); background = rounded(TEXT, 8); setPadding(dp(4), dp(4), dp(4), dp(4))
            }, wrap())
            addView(column(Gravity.START,
                text(getString(R.string.streams_scan, addon.name), BODY, bold = true).onArt(),
                text(if (torrentsOnly) R.string.streams_scan_debrid else R.string.streams_scan_key,
                    SMALL, color = TEXT_2).onArt().marginTop(6),
            ), LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(16) })
        }
    }

    /**
     * The order to try sources in: when the player asked for a lower quality, the tallest that's left first; then the
     * file played last time for this video (debrid links expire, so the link is fresh but the release is the same), then
     * the release the previous episode used (AIOStreams' bingeGroup), then the addon's own order, with releases above the
     * screen's resolution or HDR on a screen without it moved down, 3D and hard-coded subtitles last, and then Settings'
     * stream preferences. The sort is stable, so ties keep the addon's order.
     */
    private fun rank(streams: List<Stream>, videoId: String): List<Stream> =
        StreamsResolver.rank(this, streams, videoId, intent.getStringExtra("id"), intent.getIntExtra("maxHeight", 0))

    private fun preference(): (Stream) -> Int = StreamsResolver.preference(this)

    private fun wanted(s: Stream): Boolean =
        StreamsResolver.wanted(this, s, intent.getIntExtra("maxHeight", 0))

    private fun launchPlayer(sources: String, picked: Boolean = false) {
        startActivity(Intent(this, PlayerActivity::class.java).putExtras(intent)
            .putExtra("sources", sources)
            .apply { if (picked) putExtra("picked", true) })
        // Clear initial resume flags so backing out and picking another source uses saved playback progress.
        intent.removeExtra("resumeAt")
        intent.removeExtra("startOver")
    }

    private fun streamRow(s: Stream, addon: String, best: Boolean): View {
        val quality = text(if (s.height > 0) "${s.height}p" else getString(R.string.streams_auto), BODY, bold = true).onArt()
        val detail = if (asAddonWrites) addonRowText(s, best) else LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        if (!asAddonWrites) sourceFacts(detail, s, addon, best)
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), if (asAddonWrites) dp(7) else 0, dp(12), if (asAddonWrites) dp(7) else 0)
            if (asAddonWrites) minimumHeight = dp(ROW_H)
            addView(quality, LinearLayout.LayoutParams(dp(QUALITY_W), -2))
            addView(detail, LinearLayout.LayoutParams(0, -2, 1f))
            addView(text(sourceSize(s.size), BODY, bold = true).onArt().apply { gravity = Gravity.END },
                LinearLayout.LayoutParams(dp(72), -2))
            rowFocus(8) { focused ->
                if (focused) addonText.text = addonWords(s)
                alpha = if (!focused && s.height in 1..719) 0.48f else 1f
                elevation = if (focused) dp(5).toFloat() else 0f
            }
            alpha = if (s.height in 1..719) 0.48f else 1f
            setOnClickListener {
                // Hand the player the chosen source first, then every other playable source, so its Audio tab can
                // list all dub languages and downshift through the quality ladder (a single source showed none).
                val chosen = JSONArray((listOf(s) + playableStreams.filter { it !== s }).map { it.toJson() }).toString()
                // Opened from the player (Change stream): it's still there, paused, and plays this from the same second.
                if (intent.getBooleanExtra("fromPlayer", false)) {
                    setResult(RESULT_OK, Intent().putExtra("sources", chosen))
                    return@setOnClickListener finish()
                }
                launchPlayer(chosen, picked = true)
            }
        }
    }

    /** Settings › Source list › As the add-on writes it: the add-on's own lines, as Stremio shows them. The built-in
     *  source (Moviebox/House) is shown under the operator's brand name, not the hardcoded "Alder". */
    private fun addonRowText(s: Stream, best: Boolean) = column(Gravity.START).apply {
        val name = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        if (best) name.addView(bestTag(), wrap().apply { marginEnd = dp(7) })
        val sourceName = if (s.title == internalSourceName(context)) Branding.name(context) else s.title
        name.addView(text(sourceName.lines().map(String::trim).filter(String::isNotEmpty).joinToString(" "), SMALL, bold = true, color = TEXT_2)
            .onArt().apply { maxLines = 1; ellipsize = TextUtils.TruncateAt.END })
        addView(name)
        // Every line the add-on wrote, run together: AIOStreams puts one fact per line, which fit three sources a screen.
        val desc = if (s.title == internalSourceName(context)) Branding.brand(s.description, context) else s.description
        addView(text(desc.lines().map(String::trim).filter(String::isNotEmpty).joinToString("  ·  "), SMALL, color = TEXT)
            .onArt().apply { maxLines = 2; ellipsize = TextUtils.TruncateAt.END }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(2) })
    }

    private fun bestTag() = text(getString(R.string.streams_best_match).uppercase(), 9f, bold = true, color = BASE).apply {
        letterSpacing = 0.04f
        background = rounded(TUNGSTEN, 3)
        setPadding(dp(5), dp(2), dp(5), dp(2))
    }

    /** Settings › Source list › Clean: Alder's columns, read from the add-on's names (see Stream). */
    private fun sourceFacts(detail: LinearLayout, s: Stream, addon: String, best: Boolean) {
        if (best) detail.addView(bestTag(), wrap().apply { marginEnd = dp(7) })
        detail.addView(text(sourceSummary(s), BODY, bold = true, color = TEXT_2).onArt().apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END; maxWidth = dp(if (best) 190 else 215)
        }, wrap().apply { marginEnd = dp(6) })
        // The debrid service first ("RD ⚡": cached on Real-Debrid, starts at once), then the release's own tags.
        val sourceTag = if (s.torrent != null) getString(R.string.streams_tag_p2p) else s.debrid?.tag
        // Release and audio are in the summary already; seeders follow P2P, as they say whether it will start.
        val shared = listOf("BluRay", "WEB", "Atmos", "TrueHD", "DTS-HD")
        val spoken = spokenTag(s)
        (listOfNotNull(sourceTag, spoken) + s.tags.filter { it !in shared }.take((if (best) 1 else 2) - (if (spoken != null) 1 else 0))).forEach { tag ->
            val words = when (tag) {
                "Multi audio" -> getString(R.string.streams_tag_multi_audio)
                "Dub" -> getString(R.string.streams_tag_dub)
                "Hard subs" -> getString(R.string.streams_tag_hard_subs)
                else -> tag
            }
            detail.addView(text(words.uppercase(), 9f, bold = true, color = TUNGSTEN).apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END // a long name (PORTUGUESE) stays on one line, not three
                letterSpacing = 0.03f
                background = GradientDrawable().apply {
                    setColor(Color.TRANSPARENT); cornerRadius = dp(3).toFloat(); setStroke(dp(1), 0x80F3D9B1.toInt())
                }
                setPadding(dp(4), dp(1), dp(4), dp(1))
            }, wrap().apply { marginEnd = dp(5) })
        }
        if (s.torrent != null) s.seeders?.let { n ->
            detail.addView(text("👤 $n", SMALL, bold = true, color = TEXT_2).onArt(), wrap().apply { marginEnd = dp(6) })
        }
        // Upright there is no room for the provider's name beside the tags: it only showed as "Strea…".
        if (upright) return
        val provider = s.title.lineSequence().firstOrNull().orEmpty().substringBefore('(')
            .replace(Regex("^\\[[^]]+]\\s*"), "").trim().takeIf { it.isNotBlank() && !it.matches(Regex("\\d+p")) } ?: addon
        detail.addView(text(provider, SMALL, color = TEXT_3).onArt().apply {
            maxLines = 1; ellipsize = TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, -2, 1f))
    }

    private fun presetName(): String {
        val release = Settings.release(this)
        val hdr = Settings.hdrPref(this)
        val height = Settings.maxHeight(this)
        val size = Settings.maxSizeGb(this)
        return when {
            release == "" && hdr == "" && height == 0 && size == 0 -> getString(R.string.preset_addon_order)
            release == "remux" && hdr == "dv" && height == 0 && size == 0 -> getString(R.string.preset_best_picture)
            release == "encode" && hdr == "" && height == 0 && size == 20 -> getString(R.string.preset_balanced)
            release == "web" && hdr == "" && height == 1080 && size == 10 -> getString(R.string.preset_fast_start)
            else -> getString(R.string.custom)
        }
    }

    /** [noSourceReasons] in the viewer's language. */
    private val sourceWords by lazy { object : SourceWords() {
        override fun failed(names: String) = bt(R.string.no_sources_failed, names)
        override fun torrentsOnly(names: String) = getString(R.string.no_sources_torrents, names)
        override fun linksOnly(names: String) = bt(R.string.no_sources_links, names)
        override fun unplayable(count: Int) = plural(R.plurals.no_sources_unplayable, count)
        override fun none() = getString(R.string.no_sources_none)
        override fun reason(e: Throwable) = when (val english = failureReason(e)) {
            "key or sign-in refused" -> getString(R.string.failure_refused)
            "too many requests" -> getString(R.string.failure_too_many)
            "having problems" -> getString(R.string.failure_server)
            "timed out" -> getString(R.string.failure_timeout)
            "address not found" -> getString(R.string.failure_no_address)
            "connection refused" -> getString(R.string.failure_connection)
            "secure connection failed" -> getString(R.string.failure_secure)
            "not a source list" -> getString(R.string.failure_not_sources)
            "error" -> getString(R.string.failure_error)
            else -> english // the add-on's own words ("HTTP 400")
        }
    } }

    private companion object {
        const val TRY = 3
        const val NAME_SIZE = 23f // sp, the title or episode name in the header
        const val QUALITY_W = 76 // dp, wide enough for "QUALITY" in spaced capitals
        const val ROW_H = 38 // dp a source row: eight fit above the help line, as on the mock
    }
}

/** In [language] by its names: it names that language, or it's multi/dual audio without naming a different one, or (English) it names none. */
internal fun streamSpeaks(s: Stream, language: String): Boolean {
    val base = Languages.base(language)
    return base in s.audioLanguages || (base == "en" && s.audioLanguages.isEmpty()) ||
        (s.multiAudio && (s.audioLanguages.isEmpty() || base == "en"))
}

/** The audio a source names, [audioLanguage] first: "Dutch", "Dutch + English", "Dutch +3". */
internal fun streamSpokenTag(s: Stream, audioLanguage: String): String? {
    val mine = Languages.base(audioLanguage)
    val codes = s.audioLanguages.sortedWith(compareBy({ it != mine }, { it != "en" }, ::languageName))
    if (codes.isEmpty() || codes == listOf("en")) return null
    return languageName(codes[0]) + when (codes.size) {
        1 -> ""
        2 -> " + " + languageName(codes[1])
        else -> " +${codes.size - 1}"
    }
}

internal fun languageName(code: String) =
    Locale(code).getDisplayLanguage(Locale.getDefault()).ifBlank { code }.replaceFirstChar { it.titlecase(Locale.getDefault()) }

/** A source's own words on one run: "Torrentio 4k  —  Night of the Living Dead 1968 2160p BluRay  ·  👤 52 💾 4.35 GB ⚙️ YTS". */
internal fun addonWords(s: Stream): String = listOf(s.title, s.description)
    .map { it.lines().map(String::trim).filter(String::isNotEmpty).joinToString("  ·  ") }
    .filter(String::isNotEmpty).joinToString("  —  ")

internal fun sourceSize(size: Long): String = when {
    size <= 0 -> "—"
    size >= 1_000_000_000 -> String.format(Locale.US, "%.1f GB", size / 1_000_000_000.0)
    else -> "${(size / 1_000_000.0).toInt()} MB"
}

internal fun sourceSummary(s: Stream): String {
    val words = "${s.filename} ${s.title} ${s.description}".lowercase()
    val release = when {
        s.remux || s.bluray -> "BluRay"
        s.web -> "WEB"
        "hdtv" in words -> "HDTV"
        "sdtv" in words -> "SDTV"
        else -> "Source"
    }
    val codec = when {
        Regex("\\bav1\\b").containsMatchIn(words) -> "AV1"
        Regex("hevc|[xh].?265").containsMatchIn(words) -> "HEVC"
        Regex("avc|[xh].?264").containsMatchIn(words) -> "AVC"
        else -> null
    }
    return listOfNotNull(release, codec, audioSummary(words)).joinToString(" · ")
}

/**
 * What went wrong when nothing is playable, one plain line each: add-ons that failed (and how), add-ons that only found
 * torrents (they need a debrid service) or only links for a browser or YouTube, and sources in a format this TV can't
 * decode.
 */
internal fun noSourceReasons(names: List<String>, failures: Array<Throwable?>, torrents: IntArray, links: IntArray, unplayable: Int,
                             words: SourceWords = SourceWords()): List<String> {
    val linkOnly = names.indices.filter { failures[it] == null && torrents[it] == 0 && links[it] > 0 }.map { names[it] }
    return (hiddenSourceReasons(names, failures, torrents, words) + listOfNotNull(
        linkOnly.takeIf { it.isNotEmpty() }?.let { words.linksOnly(it.joinToString(", ")) },
        unplayable.takeIf { it > 0 }?.let(words::unplayable),
    )).ifEmpty { listOf(words.none()) }
}

/**
 * The add-ons that gave nothing the viewer can fix, shown under a list that has other sources too: ones that failed,
 * and ones that only found torrents (no debrid service). Browser links and formats the TV can't decode stay out: a
 * trailer add-on or one 10-bit release would put a line under every list.
 */
internal fun hiddenSourceReasons(names: List<String>, failures: Array<Throwable?>, torrents: IntArray,
                                 words: SourceWords = SourceWords()): List<String> {
    val failed = names.indices.filter { failures[it] != null }.map { "${names[it]} (${words.reason(failures[it]!!)})" }
    val torrentOnly = names.indices.filter { failures[it] == null && torrents[it] > 0 }.map { names[it] }
    return listOfNotNull(
        failed.takeIf { it.isNotEmpty() }?.let { words.failed(it.joinToString(", ")) },
        torrentOnly.takeIf { it.isNotEmpty() }?.let { words.torrentsOnly(it.joinToString(", ")) },
    )
}

/** The lines of [noSourceReasons]: English here, the viewer's language from StreamsActivity. */
internal open class SourceWords {
    open fun failed(names: String) = "Couldn't get sources from $names. Try again, or check the add-on in ${internalSourceName()}."
    open fun torrentsOnly(names: String) =
        "$names found only torrents. A TV plays torrents through a debrid service, such as Real-Debrid, connected in the add-on's settings."
    open fun linksOnly(names: String) = "$names only has links that open in a browser or on YouTube, which Alder can't play."
    open fun unplayable(count: Int) = "$count ${if (count == 1) "source needs" else "sources need"} a video format this device can't decode."
    open fun none() = "Your add-ons have no sources for this title."
    open fun reason(e: Throwable) = failureReason(e)
}

/** An add-on refused the request: its key or account expired, or was never set up. */
internal fun refusedKey(e: Throwable) = e is HttpError && (e.code == 401 || e.code == 403)

internal fun failureReason(e: Throwable): String = when {
    refusedKey(e) -> "key or sign-in refused"
    e is HttpError && e.code == 429 -> "too many requests"
    e is HttpError && e.code >= 500 -> "having problems"
    e is java.net.SocketTimeoutException -> "timed out"
    e is java.net.UnknownHostException -> "address not found"
    e is java.net.ConnectException -> "connection refused"
    e is javax.net.ssl.SSLException -> "secure connection failed"
    e is org.json.JSONException -> "not a source list"
    e is HttpError -> "HTTP ${e.code}"
    else -> "error"
}
