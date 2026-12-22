/*
 * Copyright (C) 2016 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */


/*
* This is a fork of media3 subrip parses as the developers fear a flexible player, and open classes.
*/
package com.lagradost.cloudstream3.ui.player

import android.text.Html
import android.text.Spanned
import android.text.TextUtils
import androidx.annotation.VisibleForTesting
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Format.CueReplacementBehavior
import androidx.media3.common.text.Cue
import androidx.media3.common.text.Cue.AnchorType
import androidx.media3.common.util.Consumer
import androidx.media3.common.util.Log
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.text.CuesWithTiming
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.text.SubtitleParser.OutputOptions
import com.google.common.base.Preconditions.checkNotNull
import com.google.common.collect.ImmutableList
import java.nio.charset.Charset
import java.nio.charset.StandardCharsets
import java.util.regex.Matcher
import java.util.regex.Pattern

/** A [SubtitleParser] for SubRip.  */
@UnstableApi
class CustomSubripParser : SubtitleParser {
    private val textBuilder: StringBuilder = StringBuilder()
    private val tags: ArrayList<String> = ArrayList()
    private val parsableByteArray: ParsableByteArray = ParsableByteArray()

    override fun getCueReplacementBehavior(): @CueReplacementBehavior Int {
        return CUE_REPLACEMENT_BEHAVIOR
    }

    override fun parse(
        data: ByteArray,
        offset: Int,
        length: Int,
        outputOptions: OutputOptions,
        output: Consumer<CuesWithTiming>
    ) {
        parsableByteArray.reset(data,  /* limit= */offset + length)
        parsableByteArray.setPosition(offset)
        val charset = detectUtfCharset(parsableByteArray)

        val cuesWithTimingBeforeRequestedStartTimeUs: MutableList<CuesWithTiming>? =
            if (outputOptions.startTimeUs != C.TIME_UNSET && outputOptions.outputAllCues)
                ArrayList<CuesWithTiming>()
            else
                null
        var currentLine: String?
        while ((parsableByteArray.readLine(charset).also { currentLine = it }) != null) {
            if (currentLine!!.isEmpty()) {
                // Skip blank lines.
                continue
            }

            // Audit-25 #39: SRT files without index lines are
            // common; the timing line itself was treated as an
            // invalid index and every cue was skipped. Accept a
            // timing line directly, or an index line followed by
            // the timing line.
            if (!SUBRIP_TIMING_LINE.matcher(currentLine).matches()) {
                try {
                    currentLine.trim().toInt()
                } catch (_: NumberFormatException) {
                    Log.w(TAG, "Skipping invalid subtitle line")
                    continue
                }

                // Read and parse the timing line.
                currentLine = parsableByteArray.readLine(charset)
                if (currentLine == null) {
                    Log.w(TAG, "Unexpected end")
                    break
                }
            }

            val startTimeUs: Long
            var endTimeUs: Long
            val matcher = SUBRIP_TIMING_LINE.matcher(currentLine)
            if (matcher.matches()) {
                // Audit-10 #18: the timecode groups are
                // unbounded digit runs — a component with 19+
                // digits matches the regex but overflows
                // toLong() inside parseTimecode, and that
                // exception used to abort the WHOLE subtitle
                // file. Skip just this cue, like the invalid
                // index/timing lines around here.
                try {
                    startTimeUs = parseTimecode(matcher,  /* groupOffset= */1)
                    endTimeUs = parseTimecode(matcher,  /* groupOffset= */6)
                    // Audit-29 A#13: end <= start (broken authoring
                    // tools) produced negative-duration cues.
                    if (endTimeUs <= startTimeUs) endTimeUs = startTimeUs + 1_000_000L
                } catch (_: NumberFormatException) {
                    Log.w(TAG, "Skipping invalid subtitle line")
                    continue
                }
            } else {
                Log.w(TAG, "Skipping invalid subtitle line")
                continue
            }

            // Read and parse the text and tags.
            textBuilder.setLength(0)
            tags.clear()
            currentLine = parsableByteArray.readLine(charset)
            while (!TextUtils.isEmpty(currentLine)) {
                // Audit-30 A#23: a cue with no blank line
                // accumulated the whole file into one cue
                // (and one Html.fromHtml). Cap cue text;
                // lines are still consumed.
                if (textBuilder.length < 8192) {
                    if (textBuilder.isNotEmpty()) {
                        textBuilder.append("<br>")
                    }
                    textBuilder.append(
                        processLine(currentLine!!, tags).take(8192)
                    )
                }
                currentLine = parsableByteArray.readLine(charset)
            }

            @Suppress("DEPRECATION")
            val text = Html.fromHtml(textBuilder.toString())

            var alignmentTag: String? = null
            for (i in tags.indices) {
                val tag = tags[i]
                if (tag.matches(SUBRIP_ALIGNMENT_REGEX)) {
                    alignmentTag = tag
                    // Subsequent alignment tags should be ignored.
                    break
                }
            }
            if (outputOptions.startTimeUs == C.TIME_UNSET || endTimeUs >= outputOptions.startTimeUs) {
                output.accept(
                    CuesWithTiming(
                        ImmutableList.of<Cue>(buildCue(text, alignmentTag)),
                        startTimeUs,  /* durationUs= */
                        endTimeUs - startTimeUs
                    )
                )
            } else cuesWithTimingBeforeRequestedStartTimeUs?.add(
                CuesWithTiming(
                    ImmutableList.of<Cue>(buildCue(text, alignmentTag)),
                    startTimeUs,  /* durationUs= */
                    endTimeUs - startTimeUs
                )
            )
        }
        if (cuesWithTimingBeforeRequestedStartTimeUs != null) {
            for (cuesWithTiming in cuesWithTimingBeforeRequestedStartTimeUs) {
                output.accept(cuesWithTiming)
            }
        }
    }

    /**
     * Determine UTF encoding of the byte array from a byte order mark (BOM), defaulting to UTF-8 if
     * no BOM is found.
     */
    private fun detectUtfCharset(data: ParsableByteArray): Charset {
        val charset = data.readUtfCharsetFromBom()
        return charset ?: StandardCharsets.UTF_8
    }

    /**
     * Trims and removes tags from the given line. The removed tags are added to `tags`.
     *
     * @param line The line to process.
     * @param tags A list to which removed tags will be added.
     * @return The processed line.
     */
    private fun processLine(line: String, tags: ArrayList<String>): String {
        var line = line
        line = line.trim { it <= ' ' }

        var removedCharacterCount = 0
        val processedLine = StringBuilder(line)
        val matcher = SUBRIP_TAG_PATTERN.matcher(line)
        while (matcher.find()) {
            val tag = matcher.group()
            // Audit-30 A#23: tag list per cue unbounded.
            if (tags.size < 64) tags.add(tag)
            val start = matcher.start() - removedCharacterCount
            val tagLength = tag.length
            processedLine.replace(start,  /* end= */start + tagLength,  /* str= */"")
            removedCharacterCount += tagLength
        }

        return processedLine.toString()
    }

    /**
     * Build a [Cue] based on the given text and alignment tag.
     *
     * @param text The text.
     * @param alignmentTag The alignment tag, or `null` if no alignment tag is available.
     * @return Built cue
     */
    private fun buildCue(text: Spanned, alignmentTag: String?): Cue {
        val cue = Cue.Builder().setText(text)
        if (alignmentTag == null) {
            return cue.build()
        }

        // Horizontal alignment.
        when (alignmentTag) {
            ALIGN_BOTTOM_LEFT, ALIGN_MID_LEFT, ALIGN_TOP_LEFT -> cue.setPositionAnchor(Cue.ANCHOR_TYPE_START)
            ALIGN_BOTTOM_RIGHT, ALIGN_MID_RIGHT, ALIGN_TOP_RIGHT -> cue.setPositionAnchor(Cue.ANCHOR_TYPE_END)
            ALIGN_BOTTOM_MID, ALIGN_MID_MID, ALIGN_TOP_MID -> cue.setPositionAnchor(Cue.ANCHOR_TYPE_MIDDLE)
            else -> cue.setPositionAnchor(Cue.ANCHOR_TYPE_MIDDLE)
        }

        // Vertical alignment.
        when (alignmentTag) {
            ALIGN_BOTTOM_LEFT, ALIGN_BOTTOM_MID, ALIGN_BOTTOM_RIGHT -> cue.setLineAnchor(Cue.ANCHOR_TYPE_END)
            ALIGN_TOP_LEFT, ALIGN_TOP_MID, ALIGN_TOP_RIGHT -> cue.setLineAnchor(Cue.ANCHOR_TYPE_START)
            ALIGN_MID_LEFT, ALIGN_MID_MID, ALIGN_MID_RIGHT -> cue.setLineAnchor(Cue.ANCHOR_TYPE_MIDDLE)
            else -> cue.setLineAnchor(Cue.ANCHOR_TYPE_MIDDLE)
        }

        return cue.setPosition(getFractionalPositionForAnchorType(cue.getPositionAnchor()))
            .setLine(
                getFractionalPositionForAnchorType(cue.getLineAnchor()),
                Cue.LINE_TYPE_FRACTION
            )
            .build()
    }

    companion object {
        /**
         * The [CueReplacementBehavior] for consecutive [CuesWithTiming] emitted by this
         * implementation.
         */
        const val CUE_REPLACEMENT_BEHAVIOR: @CueReplacementBehavior Int =
            Format.CUE_REPLACEMENT_BEHAVIOR_MERGE

        // Fractional positions for use when alignment tags are present.
        private const val START_FRACTION = 0.08f
        private const val END_FRACTION = 1 - START_FRACTION
        private const val MID_FRACTION = 0.5f

        private const val TAG = "SubripParser"

        // The google devs are useless, this entire class is just to override this
        private const val SUBRIP_TIMECODE = "(?:(\\d+):)?(\\d+):(\\d+)(?:[,.](\\d+))?"
        // Audit-29 A#13: positioned SRT cues append coordinates
        // after the end timecode ("X1:10 X2:600 Y1:400 Y2:450");
        // the anchored pattern rejected the whole cue.
        private val SUBRIP_TIMING_LINE: Pattern =
            Pattern.compile("\\s*($SUBRIP_TIMECODE)\\s*-->\\s*($SUBRIP_TIMECODE)(\\s+.*)?\\s*")

        // NOTE: Android Studio's suggestion to simplify '\\}' is incorrect [internal: b/144480183].
        private val SUBRIP_TAG_PATTERN: Pattern = Pattern.compile("\\{\\\\.*?\\}")
        private const val SUBRIP_ALIGNMENT_TAG = "\\{\\\\an[1-9]\\}"

        // Audit-14 #53: compiled once — toRegex() used to run
        // for every alignment tag of every cue (thousands per
        // subtitle file).
        private val SUBRIP_ALIGNMENT_REGEX = SUBRIP_ALIGNMENT_TAG.toRegex()

        // Alignment tags for SSA V4+.
        private const val ALIGN_BOTTOM_LEFT = "{\\an1}"
        private const val ALIGN_BOTTOM_MID = "{\\an2}"
        private const val ALIGN_BOTTOM_RIGHT = "{\\an3}"
        private const val ALIGN_MID_LEFT = "{\\an4}"
        private const val ALIGN_MID_MID = "{\\an5}"
        private const val ALIGN_MID_RIGHT = "{\\an6}"
        private const val ALIGN_TOP_LEFT = "{\\an7}"
        private const val ALIGN_TOP_MID = "{\\an8}"
        private const val ALIGN_TOP_RIGHT = "{\\an9}"

        private fun parseTimecode(matcher: Matcher, groupOffset: Int): Long {
            // Audit-13 #20: exact arithmetic — Audit-10 #18's
            // NumberFormatException catch only covers digit runs
            // too long for Long; a 10-digit hour still PARSED and
            // then wrapped silently in the multiplications below
            // (Long arithmetic wraps), producing a negative
            // timestamp that reached the cue instead of the cue
            // being skipped. Convert overflow into the same
            // NumberFormatException the caller already handles.
            try {
                val hours = matcher.group(groupOffset + 1)
                var timestampMs =
                    if (hours != null) Math.multiplyExact(hours.toLong(), 3_600_000L) else 0
                timestampMs = Math.addExact(
                    timestampMs,
                    Math.multiplyExact(
                        checkNotNull(matcher.group(groupOffset + 2)).toLong(), 60_000L
                    )
                )
                timestampMs = Math.addExact(
                    timestampMs,
                    Math.multiplyExact(
                        checkNotNull(matcher.group(groupOffset + 3)).toLong(), 1_000L
                    )
                )
                val millis = matcher.group(groupOffset + 4)

                timestampMs = Math.addExact(
                    timestampMs,
                    when (millis?.length) {
                        null -> 0L
                        1 -> millis.toLong() * 100L
                        2 -> millis.toLong() * 10L
                        3 -> millis.toLong() * 1L
                        else -> millis.substring(0, 3).toLong()
                    }
                )

                return Math.multiplyExact(timestampMs, 1_000L)
            } catch (e: ArithmeticException) {
                throw NumberFormatException("Timecode overflow: ${e.message}")
            }
        }

        // TODO(b/289983417): Make package-private again, once it is no longer needed in
        // DelegatingSubtitleDecoderWithSubripParserTest.java (i.e. legacy subtitle flow is removed)
        @VisibleForTesting(otherwise = VisibleForTesting.Companion.PRIVATE)
        fun getFractionalPositionForAnchorType(anchorType: @AnchorType Int): Float {
            return when (anchorType) {
                Cue.ANCHOR_TYPE_START -> START_FRACTION
                Cue.ANCHOR_TYPE_MIDDLE -> MID_FRACTION
                Cue.ANCHOR_TYPE_END -> END_FRACTION
                Cue.TYPE_UNSET ->         // Should never happen.
                    throw IllegalArgumentException()

                else ->
                    throw IllegalArgumentException()
            }
        }
    }
}