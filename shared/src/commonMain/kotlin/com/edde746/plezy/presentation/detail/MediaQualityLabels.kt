package com.edde746.plezy.presentation.detail

import com.edde746.plezy.format.formatAudioDescription
import com.edde746.plezy.format.formatByteSize
import com.edde746.plezy.format.formatVideoCodec
import com.edde746.plezy.format.versionResolutionLabel
import com.edde746.plezy.model.MediaItem
import com.edde746.plezy.model.MediaStream
import com.edde746.plezy.model.MediaStreamKind
import com.edde746.plezy.model.MediaVersion

/**
 * The quality badges of [item]'s version [versionIndex] (the first when out of range): the resolution ("4K", "1080p"),
 * the dynamic range ("DV", "DV P8" or "HDR") and the audio ("TrueHD · Atmos", "E-AC3 · 5.1"). Empty without versions.
 */
fun mediaQualityLabels(item: MediaItem, versionIndex: Int = 0): List<String> {
    val version = selectedVersion(item.mediaVersions, versionIndex) ?: return emptyList()
    return buildList {
        resolution(version)?.let(::add)
        dynamicRange(firstStream(version, MediaStreamKind.VIDEO))?.let(::add)
        audioLabel(selectedAudio(version))?.let(::add)
    }
}

/**
 * [mediaQualityLabels] as a card has room for them: the resolution and the dynamic range as they are, the audio as its
 * layout alone ("EAC3 5.1" is "5.1", "TrueHD Atmos" is "Atmos"). Stereo and mono say nothing worth a badge.
 */
/**
 * A card's picture quality as one quiet line: the resolution, then the dynamic range without its profile ("4K HDR",
 * "1080p DV", "720p"). No audio. Null without a version to read it from.
 */
fun cardQualityLine(item: MediaItem): String? {
    val version = selectedVersion(item.mediaVersions, 0) ?: return null
    val range = dynamicRange(firstStream(version, MediaStreamKind.VIDEO))?.let { if (it.startsWith("DV")) "DV" else it }
    return listOfNotNull(resolution(version), range).joinToString(" ").ifEmpty { null }
}

fun cardQualityLabels(item: MediaItem): List<String> = mediaQualityLabels(item).mapNotNull { label ->
    val last = label.substringAfterLast(' ')
    when {
        last == "Atmos" || last == "DTS:X" -> last
        last.length == 3 && last[1] == '.' && last[0].isDigit() && last[2].isDigit() -> last.takeIf { it[0] > '2' }
        last.equals("Stereo", ignoreCase = true) || last.equals("Mono", ignoreCase = true) -> null
        else -> label
    }
}.distinct().take(3)

/** The picture half of [mediaQualityLabels] with the video codec: "4K", "HEVC", "DV". */
fun mediaVideoLabels(item: MediaItem, versionIndex: Int = 0): List<String> {
    val version = selectedVersion(item.mediaVersions, versionIndex) ?: return emptyList()
    val video = firstStream(version, MediaStreamKind.VIDEO)
    return buildList {
        resolution(version)?.let(::add)
        (video?.codec ?: version.videoCodec)?.trim()?.takeIf { it.isNotEmpty() }?.let { add(formatVideoCodec(it)) }
        dynamicRange(video)?.let(::add)
    }
}

/** The version's files' total size ("4.2 GB"); null when any part's size is unknown. */
fun mediaSizeLabel(item: MediaItem, versionIndex: Int = 0): String? =
    selectedVersion(item.mediaVersions, versionIndex)?.sizeBytes?.let(::formatByteSize)

private fun selectedVersion(versions: List<MediaVersion>?, index: Int): MediaVersion? =
    versions?.getOrNull(index) ?: versions?.firstOrNull()

private fun resolution(version: MediaVersion): String? =
    versionResolutionLabel(version.videoResolution, version.width, version.height)

private fun dynamicRange(video: MediaStream?): String? = when {
    video == null -> null
    video.dolbyVision -> video.dolbyVisionProfile?.takeIf { it > 0 }?.let { "DV P$it" } ?: "DV"
    video.hdr -> "HDR"
    else -> null
}

private fun firstStream(version: MediaVersion, kind: MediaStreamKind): MediaStream? =
    version.parts.firstNotNullOfOrNull { part -> part.streams.firstOrNull { it.kind == kind } }

/** The selected audio track, else the container's default, else the first. */
private fun selectedAudio(version: MediaVersion): MediaStream? {
    val audio = version.parts.flatMap { part -> part.streams.filter { it.kind == MediaStreamKind.AUDIO } }
    return audio.firstOrNull { it.selected } ?: audio.firstOrNull { it.isDefault } ?: audio.firstOrNull()
}

private fun audioLabel(stream: MediaStream?): String? {
    if (stream == null) return null
    val atmos = listOfNotNull(stream.codec, stream.title, stream.displayTitle).any { it.contains("atmos", ignoreCase = true) }
    return formatAudioDescription(stream.codec, stream.channels, atmos = atmos)
}
