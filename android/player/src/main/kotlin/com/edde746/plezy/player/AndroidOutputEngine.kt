package com.edde746.plezy.player

import com.edde746.plezy.playback.PlayerEngine
import com.edde746.plezy.playback.output.DecoderHold

/**
 * What the Android output host (display mode switching, passthrough) needs from a video engine beyond [PlayerEngine]:
 * implemented by the Nova engine ([com.edde746.plezy.nova.NovaPlayerEngine]).
 */
interface AndroidOutputEngine : PlayerEngine {
    fun holdDecoder(): DecoderHold
    fun holdForDisplay(held: Boolean)
    fun refreshDecoder()
    fun setAudioPassthrough(codecs: List<String>)
}
