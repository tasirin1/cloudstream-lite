package com.lagradost.cloudstream3.ui.player

import android.content.Context
import android.text.Layout
import android.text.SpannableStringBuilder
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.text.Cue
import androidx.media3.common.util.Consumer
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.SimpleSubtitleDecoder
import androidx.media3.extractor.text.Subtitle
import androidx.media3.extractor.text.SubtitleDecoder
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.text.dvb.DvbParser
import androidx.media3.extractor.text.pgs.PgsParser
import androidx.media3.extractor.text.ssa.SsaParser
import androidx.media3.extractor.text.ttml.TtmlParser
import androidx.media3.extractor.text.tx3g.Tx3gParser
import androidx.media3.extractor.text.webvtt.Mp4WebvttParser
import androidx.media3.extractor.text.webvtt.WebvttParser
import androidx.preference.PreferenceManager
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.ui.subtitles.SaveCaptionStyle
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment
import org.mozilla.universalchardet.UniversalDetector
import java.lang.ref.WeakReference
import java.nio.charset.Charset
import androidx.media3.exoplayer.text.SubtitleDecoderFactory

/**
 * @param fallbackFormat used to create a decoder based on mimetype if the subtitle string is not
 * enough to identify the subtitle format.
 */
@OptIn(UnstableApi::class)
class CustomDecoder(private val fallbackFormat: Format?) : SubtitleParser {
    companion object {
        fun updateForcedEncoding(context: Context) {
            val settingsManager = PreferenceManager.getDefaultSharedPreferences(context)
            val value = settingsManager.getString(
                context.getString(R.string.subtitles_encoding_key),
                null
            )
            overrideEncoding = if (value.isNullOrBlank()) {
                null
            } else {
                value
            }
        }

        private const val DEFAULT_MARGIN: Float = 0.05f
        const val SSA_ALIGNMENT_BOTTOM_LEFT = 1
        const val SSA_ALIGNMENT_BOTTOM_CENTER = 2
        const val SSA_ALIGNMENT_BOTTOM_RIGHT = 3
        const val SSA_ALIGNMENT_MIDDLE_LEFT = 4
        const val SSA_ALIGNMENT_MIDDLE_CENTER = 5
        const val SSA_ALIGNMENT_MIDDLE_RIGHT = 6
        const val SSA_ALIGNMENT_TOP_LEFT = 7
        const val SSA_ALIGNMENT_TOP_CENTER = 8
        const val SSA_ALIGNMENT_TOP_RIGHT = 9

        /** Subtitle offset in milliseconds.
         * Audit-7 #38: @Volatile — written from the UI thread,
         * read on the decoder thread; a plain Long can be read
         * torn in half on 32-bit devices. Same for the encoding
         * override below. */
        @Volatile
        var subtitleOffset: Long = 0
        private const val UTF_8 = "UTF-8"
        private const val TAG = "CustomDecoder"

        @Volatile
        private var overrideEncoding: String? = null
        val style: SaveCaptionStyle get() = SubtitlesFragment.getCurrentSavedStyle()
        private val locationRegex = Regex("""\{\\an(\d+)\}""", RegexOption.IGNORE_CASE)
        private val controlCharsRegex = Regex("""[\p{Cntrl}\p{Cf}]""")
        private val srtIndexRegex = Regex("""^1\s*\r?\n""")
        private val srtTimingRegex =
            Regex("""^\d{1,2}:\d{2}:\d{2}[,.]\d+\s*-->""")

        // Audit-4 #24: hoisted out of trimStr, which recompiled
        // it for every single cue.
        private val unicodeSpaceRegex =
            Regex("[\u00A0\u2000\u2001\u2002\u2003\u2004\u2005\u2006\u2007\u2008\u2009\u200A\u205F]")
        val bloatRegex =
            listOf(
                Regex(
                    """Support\s+us\s+and\s+become\s+VIP\s+member\s+to\s+remove\s+all\s+ads\s+from\s+(www\.|)OpenSubtitles(\.org|)""",
                    RegexOption.IGNORE_CASE
                ),
                Regex(
                    """Please\s+rate\s+this\s+subtitle\s+at\s+.*\s+Help\s+other\s+users\s+to\s+choose\s+the\s+best\s+subtitles""",
                    RegexOption.IGNORE_CASE
                ),
                Regex(
                    """Contact\s(www\.|)OpenSubtitles(\.org|)\s+today""",
                    RegexOption.IGNORE_CASE
                ),
                Regex(
                    """Advertise\s+your\s+product\s+or\s+brand\s+here""",
                    RegexOption.IGNORE_CASE
                ),
            )

        //https://emptycharacter.com/
        //https://www.fileformat.info/info/unicode/char/200b/index.htm
        fun trimStr(string: String): String {
            return string.trimStart().trim('\uFEFF', '\u200B').replace(
                unicodeSpaceRegex,
                " "
            )
        }

        private fun computeDefaultLineOrPosition(@Cue.AnchorType anchor: Int) = when (anchor) {
            Cue.ANCHOR_TYPE_START -> DEFAULT_MARGIN
            Cue.ANCHOR_TYPE_MIDDLE -> 0.5f
            Cue.ANCHOR_TYPE_END -> 1.0f - DEFAULT_MARGIN
            Cue.TYPE_UNSET -> Cue.DIMEN_UNSET
            else -> Cue.DIMEN_UNSET
        }

        /**
         * Fixes alignment for cues with {\anX},
         * this is common for .vtt that should be parsed as .srt
         *
         * ```
         * WEBVTT
         *
         * 00:00.000 --> 00:01.000
         * {\an1}Label 1
         *
         * 00:01.000 --> 00:02.000
         * {\an2}Label 2
         *
         * 00:02.000 --> 00:03.000
         * {\an3}Label 3
         *
         * 00:03.000 --> 00:04.000
         * {\an4}Label 4
         *
         * 00:04.000 --> 00:05.000
         * {\an5}Label 5
         *
         * 00:05.000 --> 00:06.000
         * {\an6}Label 6
         *
         * 00:06.000 --> 00:07.000
         * {\an7}Label 7
         *
         * 00:07.000 --> 00:08.000
         * {\an8}Label 8
         *
         * 00:08.000 --> 00:09.000
         * {\an9}Label 9
         * ```
         */
        fun Cue.Builder.fixSubtitleAlignment(): Cue.Builder {
            val original = text ?: return this
            // Audit-26 #44: CharSequence.trim()/replace() return a
            // plain String, discarding every span the parser set
            // (italic/bold/font color from SRT/VTT/SSA). Edit a
            // SpannableStringBuilder in place so styling survives.
            val trimmed = SpannableStringBuilder(original)
            // Audit-30 A#17: deleting one char at a time
            // shifts the whole builder per char — a cue
            // padded with megabytes of whitespace was
            // quadratic. Delete each run once.
            var start = 0
            while (start < trimmed.length &&
                trimmed[start].isWhitespace()
            ) start++
            if (start > 0) trimmed.delete(0, start)
            var end = trimmed.length
            while (end > 0 && trimmed[end - 1].isWhitespace()) end--
            if (end < trimmed.length) {
                trimmed.delete(end, trimmed.length)
            }
            // https://github.com/androidx/media/blob/main/libraries/extractor/src/main/java/androidx/media3/extractor/text/ssa/SsaStyle.java
            // exoplayer can already parse this, however for eg webvtt it fails
            locationRegex.find(trimmed)?.groupValues?.get(1)?.toIntOrNull()?.let { alignment ->
                // toLineAnchor
                this.setSubtitleAlignment(alignment)
            }

            // remove all matches, so we do not display \anx
            for (match in locationRegex.findAll(trimmed).toList().asReversed()) {
                trimmed.delete(match.range.first, match.range.last + 1)
            }
            setText(trimmed)
            return this
        }

        fun Cue.Builder.setSubtitleAlignment(alignment: Int?): Cue.Builder {
            if (alignment == null) return this
            when (alignment) {
                SSA_ALIGNMENT_BOTTOM_LEFT, SSA_ALIGNMENT_BOTTOM_CENTER, SSA_ALIGNMENT_BOTTOM_RIGHT -> Cue.ANCHOR_TYPE_END
                SSA_ALIGNMENT_MIDDLE_LEFT, SSA_ALIGNMENT_MIDDLE_CENTER, SSA_ALIGNMENT_MIDDLE_RIGHT -> Cue.ANCHOR_TYPE_MIDDLE
                SSA_ALIGNMENT_TOP_LEFT, SSA_ALIGNMENT_TOP_CENTER, SSA_ALIGNMENT_TOP_RIGHT -> Cue.ANCHOR_TYPE_START
                else -> null
            }?.let { anchor ->
                setLineAnchor(anchor)
                setLine(
                    computeDefaultLineOrPosition(anchor), Cue.LINE_TYPE_FRACTION
                )
            }
            // toPositionAnchor
            when (alignment) {
                SSA_ALIGNMENT_BOTTOM_LEFT, SSA_ALIGNMENT_MIDDLE_LEFT, SSA_ALIGNMENT_TOP_LEFT -> Cue.ANCHOR_TYPE_START
                SSA_ALIGNMENT_BOTTOM_CENTER, SSA_ALIGNMENT_MIDDLE_CENTER, SSA_ALIGNMENT_TOP_CENTER -> Cue.ANCHOR_TYPE_MIDDLE
                SSA_ALIGNMENT_BOTTOM_RIGHT, SSA_ALIGNMENT_MIDDLE_RIGHT, SSA_ALIGNMENT_TOP_RIGHT -> Cue.ANCHOR_TYPE_END
                else -> null
            }?.let { anchor ->
                setPositionAnchor(anchor)
                setPosition(computeDefaultLineOrPosition(anchor))
            }

            // toTextAlignment
            when (alignment) {
                SSA_ALIGNMENT_BOTTOM_LEFT, SSA_ALIGNMENT_MIDDLE_LEFT, SSA_ALIGNMENT_TOP_LEFT -> Layout.Alignment.ALIGN_NORMAL
                SSA_ALIGNMENT_BOTTOM_CENTER, SSA_ALIGNMENT_MIDDLE_CENTER, SSA_ALIGNMENT_TOP_CENTER -> Layout.Alignment.ALIGN_CENTER
                SSA_ALIGNMENT_BOTTOM_RIGHT, SSA_ALIGNMENT_MIDDLE_RIGHT, SSA_ALIGNMENT_TOP_RIGHT -> Layout.Alignment.ALIGN_OPPOSITE
                else -> null
            }?.let { anchor ->
                setTextAlignment(anchor)
            }
            return this
        }
    }

    private var realDecoder: SubtitleParser? = null

    // Audit-4 #25: a parse failure used to be swallowed by
    // logError alone — the user just saw subtitles silently
    // missing. Report it once per decoder instance instead of
    // toasting for every chunk of a broken file.
    private var parseFailureReported = false

    // Audit-5 #17: charset detected for this decoder's file,
    // cached after the first chunk (see getStr).
    private var detectedEncodingName: String? = null

    private fun getStr(byteArray: ByteArray): Pair<String, Charset> {
        val encoding = try {
            val encoding = overrideEncoding ?: detectedEncodingName ?: run {
                val detector = UniversalDetector()

                // Audit-30 A#17: charset detection needs a
                // sample, not the whole (possibly huge)
                // first chunk fed through the detector.
                detector.handleData(
                    byteArray, 0, minOf(byteArray.size, 65_536)
                )
                detector.dataEnd()

                detector.detectedCharset // "windows-1256"
            }.also { detected ->
                // Audit-5 #17: detection used to run fresh on
                // every chunk, and chunk boundaries could flip
                // the verdict mid-file (one encoding on this
                // chunk, another on the next) — a stretch of
                // mojibake lines. Detect once per file and reuse;
                // a user override still wins (checked first).
                if (detected != null) detectedEncodingName = detected
            }

            Log.i(
                TAG,
                "Detected encoding with charset $encoding and override = $overrideEncoding"
            )
            encoding ?: UTF_8
        } catch (e: Exception) {
            Log.e(TAG, "Failed to detect encoding throwing error")
            logError(e)
            UTF_8
        }

        return try {
            val set = charset(encoding)
            Pair(String(byteArray, set), set)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to parse using encoding $encoding")
            logError(e)
            Pair(byteArray.decodeToString(), charset(UTF_8))
        }
    }

    private fun getSubtitleParser(data: String): SubtitleParser? {
        // This way we read the subtitle file and decide what decoder to use instead of relying fully on mimetype

        // First we remove all invisible characters at the start, this is an issue in some subtitle files
        // Cntrl is control characters: https://en.wikipedia.org/wiki/Unicode_control_characters
        // Cf is formatting characters: https://www.compart.com/en/unicode/category/Cf
        // Audit-30 A#17: hoisted — this regex was compiled
        // on every parse call and matched per character.
        val trimmedText =
            data.trimStart {
                it.isWhitespace() ||
                    controlCharsRegex.matches(it.toString())
            }

        //https://github.com/LagradOst/CloudStream-2/blob/ddd774ee66810137ff7bd65dae70bcf3ba2d2489/CloudStreamForms/CloudStreamForms/Script/MainChrome.cs#L388
        val subtitleParser = when {
            // "WEBVTT" can be hidden behind invisible characters not filtered by trim
            trimmedText.take(10).contains("WEBVTT", ignoreCase = true) -> WebvttParser() // Fork fix (audit #19): take() tolerates short inputs, substring(0, 10) threw and killed the whole parse
            trimmedText.startsWith("<?xml version=\"", ignoreCase = true) -> TtmlParser()
            (trimmedText.startsWith(
                "[Script Info]",
                ignoreCase = true
            ) || trimmedText.startsWith(
                "Title:",
                ignoreCase = true
            )) -> SsaParser(fallbackFormat?.initializationData)

            // Audit-25 #39: indexless SRT starts with the timing
            // line, not "1".
            // Audit-30 A#17: any text starting with the
            // digit 1 (a title, a year) was claimed as SRT.
            // Require the index line shape or a timing line.
            srtIndexRegex.containsMatchIn(trimmedText) ||
                srtTimingRegex.containsMatchIn(trimmedText) ->
                CustomSubripParser()
            fallbackFormat != null -> {
                when (fallbackFormat.sampleMimeType) {
                    MimeTypes.TEXT_VTT -> WebvttParser()
                    MimeTypes.TEXT_SSA -> SsaParser(fallbackFormat.initializationData)
                    MimeTypes.APPLICATION_MP4VTT -> Mp4WebvttParser()
                    MimeTypes.APPLICATION_TTML -> TtmlParser()
                    MimeTypes.APPLICATION_SUBRIP -> CustomSubripParser()
                    MimeTypes.APPLICATION_TX3G -> Tx3gParser(fallbackFormat.initializationData)
                    // These decoders are not converted to parsers yet
                    // TODO
//                            MimeTypes.APPLICATION_CEA608, MimeTypes.APPLICATION_MP4CEA608 -> Cea608Decoder(
//                                mimeType,
//                                fallbackFormat.accessibilityChannel,
//                                Cea608Decoder.MIN_DATA_CHANNEL_TIMEOUT_MS
//                            )
//                            MimeTypes.APPLICATION_CEA708 -> Cea708Decoder(
//                                fallbackFormat.accessibilityChannel,
//                                fallbackFormat.initializationData
//                            )
                    MimeTypes.APPLICATION_DVBSUBS -> DvbParser(fallbackFormat.initializationData)
                    MimeTypes.APPLICATION_PGS -> PgsParser()
                    else -> null
                }
            }

            else -> null
        }
        return subtitleParser
    }

    // Audit-26 #33: a whole subtitle file is thousands of cues;
    // CopyOnWriteArrayList copied the backing array on EVERY add
    // (O(n^2) per file). A lock-guarded ArrayList appends in O(1)
    // and readers take a snapshot under the same lock.
    private val cuesLock = Any()
    private val currentSubtitleCues = ArrayList<SubtitleCue>()

    fun snapshotCues(): List<SubtitleCue> = synchronized(cuesLock) { ArrayList(currentSubtitleCues) }


    override fun parse(
        data: ByteArray,
        offset: Int,
        length: Int,
        outputOptions: SubtitleParser.OutputOptions,
        output: Consumer<CuesWithTiming>
    ) {
        val currentStyle = style
        val customOutput = Consumer<CuesWithTiming> { cue ->
            val newCue =
                CuesWithTiming(cue.cues, cue.startTimeUs, cue.durationUs)

            // Do not apply the offset to the currentSubtitleCues as those are then used for sync subs
            synchronized(cuesLock) {
                // Audit-30 A#17: retained cues were unbounded
                // for the decoder's life; a hostile file with
                // millions of cues grew this list forever.
                if (currentSubtitleCues.size < 20_000) {
                    currentSubtitleCues.add(
                        SubtitleCue(
                            newCue.startTimeUs / 1000,
                            newCue.durationUs / 1000,
                            newCue.cues.map { it.text.toString() })
                    )
                }
            }

            // offset timing for the final
            // Audit-7 #39: floor at zero — a positive offset
            // larger than an early cue's start pushed its start
            // time negative, and a negative-time cue never
            // displays, with no explanation to the user.
            // Audit-23 #62: flooring the start at zero kept
            // the full duration, stretching early cues past
            // their real end. Shrink duration by the floored
            // amount so the end time stays put.
            val shiftedStart =
                maxOf(0L, newCue.startTimeUs - subtitleOffset.times(1000))
            val flooredBy =
                (newCue.startTimeUs - subtitleOffset.times(1000))
                    .let { if (it < 0L) -it else 0L }
            val updatedCues =
                CuesWithTiming(
                    newCue.cues,
                    shiftedStart,
                    if (newCue.durationUs < 0L) newCue.durationUs
                    else maxOf(0L, newCue.durationUs - flooredBy)
                )

            output.accept(updatedCues)
        }
        // Audit-14 #55: a Log.i used to fire here on EVERY
        // parsed chunk, plus a take(30) preview log below —
        // log spam and string building on the decoder hot
        // path. The one-time "Parser selected" log stays.
        try {
            // Audit-5 #3: honor the (offset, length) window.
            // media3 hands us the decoder buffer's full backing
            // array, of which only [offset, offset+length) is this
            // sample — decoding the whole array parsed the stale
            // tail of a previous, larger sample as extra cues.
            val windowEnd = minOf(data.size, offset + length)
            val window = if (offset == 0 && windowEnd == data.size) {
                data
            } else {
                data.copyOfRange(offset, windowEnd)
            }
            // Audit-23 #15: binary subtitle formats (PGS/DVB
            // bitmaps, TX3G, MP4VTT) must not go through the
            // String round-trip below — charset decoding,
            // trimming and UTF-8 re-encoding corrupt arbitrary
            // bytes (invalid sequences become replacement
            // chars), and a sample starting with byte '1' was
            // even handed to the SubRip parser. Feed the raw
            // window to the mime-selected parser instead.
            val binaryParser = when (fallbackFormat?.sampleMimeType) {
                MimeTypes.APPLICATION_PGS -> PgsParser()
                MimeTypes.APPLICATION_DVBSUBS ->
                    DvbParser(fallbackFormat.initializationData)
                MimeTypes.APPLICATION_TX3G ->
                    Tx3gParser(fallbackFormat.initializationData)
                MimeTypes.APPLICATION_MP4VTT -> Mp4WebvttParser()
                else -> null
            }
            if (binaryParser != null) {
                if (realDecoder == null) {
                    realDecoder = binaryParser
                    Log.i(TAG, "Parser selected: $realDecoder")
                }
                realDecoder?.parse(
                    window,
                    0,
                    window.size,
                    outputOptions,
                    customOutput
                )
                parseFailureReported = false
                return
            }
            val inputString = getStr(window).first
            if (inputString.isNotBlank()) {
                var str: String = trimStr(inputString)
                realDecoder = realDecoder ?: getSubtitleParser(inputString)
                Log.i(
                    TAG,
                    "Parser selected: $realDecoder"
                )
                // Audit-6 #19: no parser matched and there is no
                // fallback format — the parse below then silently
                // does nothing and the user just sees missing
                // subtitles (the exact complaint Audit-4 #25
                // fixed for the exception path). Report it the
                // same way, once per decoder instance.
                if (realDecoder == null && !parseFailureReported) {
                    parseFailureReported = true
                    showToast(R.string.subtitle_parse_failed)
                }
                realDecoder?.let { decoder ->
                    // Audit-23 #54: TTML is XML — uppercasing the
                    // raw text broke element/attribute names and
                    // every cue vanished. SRT alignment tags
                    // ({\an8}) are case-sensitive too; restore
                    // them after uppercasing.
                    if (decoder !is SsaParser && decoder !is TtmlParser) {
                        if (currentStyle.removeBloat)
                            bloatRegex.forEach { rgx ->
                                str = str.replace(rgx, "\n")
                            }
                        if (currentStyle.upperCase) {
                            // Audit-24 #26: WebVTT tags/entities are
                            // case-sensitive; restore them.
                            str = str.uppercase()
                                .replace("{\\AN", "{\\an")
                                .replace(
                                    Regex("</?(I|B|U|FONT|C|V|RUBY|RT|LANG)(?=[\\s>.])")
                                ) { it.value.lowercase() }
                                .replace("COLOR=", "color=")
                                .replace(
                                    Regex("&(AMP|LT|GT|QUOT|APOS|NBSP);")
                                ) { it.value.lowercase() }
                        }
                    }
                }
                val array = str.toByteArray()
                // Audit-5 #3: the inner parser gets the FULL
                // re-encoded array. Passing the original length
                // clamped to array.size truncated the content
                // whenever re-encoding to UTF-8 expanded it
                // (single-byte encodings like windows-1256 grow
                // up to 2x), silently cutting off the later cues.
                realDecoder?.parse(
                    array,
                    0,
                    array.size,
                    outputOptions,
                    customOutput
                )
                // Audit-7 #17: a successful parse re-arms the
                // failure report. The flag used to stay set for
                // the instance's whole life, so after the first
                // reported failure no later, unrelated failure
                // (another file, another episode) ever surfaced
                // the toast again — back to subtitles silently
                // missing. Still once per unbroken failure run:
                // a continuously failing file does not re-toast
                // per chunk, because the flag is only cleared by
                // a success.
                //
                // Audit-8 #8: the reset ran UNCONDITIONALLY —
                // including when realDecoder == null and no parse
                // was attempted at all — so the no-parser toast
                // above re-armed itself and repeated for every
                // subtitle chunk of the episode. Only an actual
                // parse counts as a success.
                if (realDecoder != null) {
                    parseFailureReported = false
                }
            }
        } catch (e: Exception) {
            logError(e)
            // Audit-4 #25: see parseFailureReported.
            if (!parseFailureReported) {
                parseFailureReported = true
                showToast(R.string.subtitle_parse_failed)
            }
        }
    }

    override fun getCueReplacementBehavior(): Int {
        // CUE_REPLACEMENT_BEHAVIOR_REPLACE seems most compatible, change if required
        return realDecoder?.cueReplacementBehavior ?: Format.CUE_REPLACEMENT_BEHAVIOR_REPLACE
    }

    override fun reset() {
        synchronized(cuesLock) { currentSubtitleCues.clear() }
        // Audit-6 #18: detectedEncodingName is deliberately NOT
        // cleared here. reset() is a flush within the same file
        // (e.g. after a seek), and the parser (realDecoder) is
        // likewise kept — clearing only the charset made the
        // next chunk re-detect from mid-file bytes (possibly
        // mid-character), flipping the verdict the Audit-5 #17
        // per-file cache exists to keep stable, and garbling
        // the rest of the episode's subtitles.
        super.reset()
    }
}

/** See https://github.com/google/ExoPlayer/blob/release-v2/library/core/src/main/java/com/google/android/exoplayer2/text/SubtitleDecoderFactory.java */
@OptIn(UnstableApi::class)
class CustomSubtitleDecoderFactory : SubtitleDecoderFactory {

    // Audit-14 #55: built once — supportsFormat used to
    // allocate a fresh list on every call.
    private val supportedMimeTypes = setOf(
        MimeTypes.TEXT_VTT,
        MimeTypes.TEXT_SSA,
        MimeTypes.APPLICATION_TTML,
        MimeTypes.APPLICATION_MP4VTT,
        MimeTypes.APPLICATION_SUBRIP,
        MimeTypes.APPLICATION_TX3G,
        MimeTypes.APPLICATION_DVBSUBS,
        MimeTypes.APPLICATION_PGS,
    )

    override fun supportsFormat(format: Format): Boolean {
        return supportedMimeTypes.contains(format.sampleMimeType)
    }

    private var latestDecoder: WeakReference<CustomDecoder>? = null

    fun getSubtitleCues(): List<SubtitleCue>? {
        return latestDecoder?.get()?.snapshotCues()
    }

    /**
     * Decoders created here persists across reset()
     * Do not save state in the decoder which you want to reset (e.g subtitle offset)
     */
    override fun createDecoder(format: Format): SubtitleDecoder {
        val parser = CustomDecoder(format)
        // Allow garbage collection if player releases the decoder
        latestDecoder = WeakReference(parser)

        return DelegatingSubtitleDecoder(
            parser::class.simpleName + "Decoder", parser
        )
    }
}

/** We need to convert the newer SubtitleParser to an older SubtitleDecoder */
@OptIn(UnstableApi::class)
class DelegatingSubtitleDecoder(name: String, private val parser: SubtitleParser) :
    SimpleSubtitleDecoder(name) {

    override fun decode(data: ByteArray, length: Int, reset: Boolean): Subtitle {
        if (reset) {
            parser.reset()
        }
        return parser.parseToLegacySubtitle(data, 0, length);
    }
}
