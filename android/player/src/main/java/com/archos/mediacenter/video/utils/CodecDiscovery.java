// Nova Video Player (Apache License 2.0), https://github.com/nova-video-player; copied for Plezy diag's Nova engine.
// Copyright 2017 Archos SA
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//      http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.archos.mediacenter.video.utils;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.Spatializer;
import android.os.Build;
import android.view.Display;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import com.archos.shim.Logger;
import com.archos.shim.LoggerFactory;

import java.util.Arrays;
import java.util.Locale;


public class CodecDiscovery {

	private static final Logger log = LoggerFactory.getLogger(CodecDiscovery.class);
	public static final int DOVI_MODE_AUTO = 0;
	public static final int DOVI_MODE_OFF = 1;
	public static final int DOVI_MODE_FORCE = 2;
	public static final int SPATIALIZER_CAP_SUPPORTED = 1;
	public static final int SPATIALIZER_CAP_AVAILABLE = 1 << 1;
	public static final int SPATIALIZER_CAP_ENABLED = 1 << 2;
	public static final int SPATIALIZER_CAP_CAN_SPATIALIZE_5_1 = 1 << 3;
	public static final int SPATIALIZER_CAP_CAN_SPATIALIZE_7_1 = 1 << 4;

	// log4j/logback not possible since used from native it seems
	private static volatile boolean isDoViDisabled = false;
	private static volatile int doViMode = DOVI_MODE_AUTO;
	private static int hdrCapabilities = 0; // bitmask 0: none, 1: HDR10, 2: HLG, 4: HDR10+, 8: Dolby Vision

	public static boolean isCodecTypeSupported(String codecType, boolean allowSwCodec) {
		return isCodecTypeSupported(codecType, allowSwCodec, MediaCodecList.REGULAR_CODECS);
	}

	public static long getMediaCodecAudioCapabilities(boolean allowSwCodec) {
		long flags = 0;
		final MediaCodecInfo[] codecInfos;
		try {
			MediaCodecList codecList = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
			codecInfos = codecList.getCodecInfos();
		} catch (RuntimeException e) {
			log.warn("getMediaCodecAudioCapabilities: MediaCodecList query failed", e);
			return 0;
		}

		for (MediaCodecInfo codecInfo : codecInfos) {
			if (codecInfo.isEncoder() || (!allowSwCodec && isSwCodec(codecInfo))) {
				continue;
			}

			String[] types = codecInfo.getSupportedTypes();
			for (String type : types) {
				String mime = type.toLowerCase(Locale.US);
				switch (mime) {
					case "audio/ac3":
						flags |= 1L << 5;
						break;
					case "audio/eac3":
						flags |= 1L << 6;
						break;
					case "audio/eac3-joc":
						flags |= 1L << 6;
						flags |= 1L << 18;
						break;
					case "audio/vnd.dts":
					case "audio/dts":
						flags |= 1L << 7;
						break;
					case "audio/vnd.dts.hd":
					case "audio/dts-hd":
						flags |= 1L << 8;
						flags |= 1L << 29;
						break;
					case "audio/mpeg":
						flags |= 1L << 9;
						break;
					case "audio/mp4a-latm":
						flags |= 1L << 10;
						break;
					case "audio/true-hd":
					case "audio/truehd":
						flags |= 1L << 14;
						break;
					case "audio/opus":
						flags |= 1L << 20;
						break;
					default:
						break;
				}
			}
		}

		if (log.isDebugEnabled()) log.debug("getMediaCodecAudioCapabilities: allowSwCodec={} flags={}", allowSwCodec, flags);

		return flags;
	}

	public static int getSpatializerCapabilities(Context context) {
		if (Build.VERSION.SDK_INT < 32 || context == null) {
			return 0;
		}
		try {
			AudioManager audioManager = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
			if (audioManager == null) {
				return 0;
			}
			return Api32.getSpatializerCapabilities(audioManager);
		} catch (RuntimeException e) {
			log.warn("getSpatializerCapabilities: spatializer query failed", e);
			return 0;
		}
	}



	public static void displaySupportsDoVi(boolean isSupported) {
		if (log.isDebugEnabled()) log.debug("displaySupportsDoVi={}", isSupported);
		// Set bit 3 of hdrCapabilities if display supports Dolby Vision.
		if (isSupported) {
			hdrCapabilities |= 8;
		} else {
			hdrCapabilities &= ~8;
		}
	}

	public static void displaySupportsHdr10(boolean isSupported) {
		if (log.isDebugEnabled()) log.debug("displaySupportsHdr10={}", isSupported);
		// Set bit 1 of hdrCapabilities if display supports HDR10.
		if (isSupported) {
			hdrCapabilities |= 1;
		} else {
			hdrCapabilities &= ~1;
		}
	}

	public static void displaySupportsHdrHLG(boolean isSupported) {
		if (log.isDebugEnabled()) log.debug("displaySupportsHdrHLG={}", isSupported);
		// Set bit 2 of hdrCapabilities if display supports HLG.
		if (isSupported) {
			hdrCapabilities |= 2;
		} else {
			hdrCapabilities &= ~2;
		}
	}

	public static void displaySupportsHdr10Plus(boolean isSupported) {
		if (log.isDebugEnabled()) log.debug("displaySupportsHdr10Plus={}", isSupported);
		// Set bit 4 of hdrCapabilities if display supports HDR10+.
		if (isSupported) {
			hdrCapabilities |= 4;
		} else {
			hdrCapabilities &= ~4;
		}
	}

	public static void resetHdrCapabilities() {
		if (log.isDebugEnabled()) log.debug("resetHdrCapabilities");
		hdrCapabilities = 0;
	}

	// [None, HDR10, HDR HLG, HDR10+, Dolby Vision] based on display capabilities





	public static void disableDoVi(boolean isDisabled) {
		if (log.isDebugEnabled()) log.debug("disableDovi={}", isDisabled);
		setDoViMode(isDisabled ? DOVI_MODE_OFF : DOVI_MODE_AUTO);
	}

	public static void setDoViMode(int mode) {
		if (log.isDebugEnabled()) log.debug("setDoViMode={}", mode);
		doViMode = mode;
		isDoViDisabled = (mode == DOVI_MODE_OFF);
	}

	public static int getDoViMode() {
		return doViMode;
	}

	// Called from native code: true when a hardware decoder explicitly advertises the
	// profile, unlike the Force mode ranking which accepts decoders without a match.
	public static boolean isProfileAdvertised(String mimeType, int profile) {
		if (Build.VERSION.SDK_INT < 27) return false;
		try {
			for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos()) {
				try {
					if (!isCodecInfoSupported(info, mimeType, false)) continue;
					if (Build.VERSION.SDK_INT >= 29 && info.isAlias()) continue;
					MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(mimeType);
					if (caps.isFeatureRequired(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback)
							|| caps.isFeatureRequired(MediaCodecInfo.CodecCapabilities.FEATURE_TunneledPlayback)
							|| caps.profileLevels == null) continue;
					for (MediaCodecInfo.CodecProfileLevel level : caps.profileLevels) {
						if (level.profile == profile) {
							log.debug("isProfileAdvertised: {} profile={} by {}", mimeType, profile, info.getName());
							return true;
						}
					}
				} catch (RuntimeException e) {
					log.warn("Cannot inspect video codec {}", info.getName(), e);
				}
			}
		} catch (RuntimeException e) {
			log.warn("Cannot enumerate video codecs", e);
		}
		log.debug("isProfileAdvertised: {} profile={} not advertised", mimeType, profile);
		return false;
	}

	private static boolean isCodecTypeSupported(String codecType, boolean allowSwCodec, int kind) {
		MediaCodecList codecList = new MediaCodecList(kind);
		MediaCodecInfo[] codecInfos = codecList.getCodecInfos();

		for (MediaCodecInfo codecInfo : codecInfos) {
			if (isCodecInfoSupported(codecInfo, codecType, allowSwCodec)) {
				if (log.isTraceEnabled()) log.trace("isCodecTypeSupported2: codecInfo.getName {} supported", codecInfo.getName());
				return true;
			} else {
				if (log.isTraceEnabled()) log.trace("isCodecTypeSupported2: codecInfo.getName {} not supported", codecInfo.getName());
			}
		}
		return false;
	}

    // Set by the playback window before prepare; read capabilities afresh on
    // each native query rather than using the UI's post-prepare summary.
    private static volatile Display playbackDisplay;

    public static void setPlaybackDisplay(Display display) {
        playbackDisplay = display;
    }

    private static int getPlaybackHdrCapabilities() {
        Display display = playbackDisplay;
        if (Build.VERSION.SDK_INT < 24 || display == null || !display.isValid()) return -1;
        try {
            return getDisplayHdrMask(display);
        } catch (RuntimeException e) {
            log.warn("Cannot query playback display HDR capabilities", e);
            return -1;
        }
    }

    // Display.getHdrCapabilities()/HdrCapabilities are deprecated since API 34 in
    // favour of Display.Mode#getSupportedHdrTypes(), but that one is per-mode and
    // under-reports a display that can switch to an HDR mode. Keep the display-wide
    // union for consistent capability reporting across API levels.
    
    @SuppressWarnings("deprecation")
    private static int getDisplayHdrMask(Display display) {
        Display.HdrCapabilities caps = display.getHdrCapabilities();
        if (caps == null) return -1;
        int mask = 0;
        for (int type : caps.getSupportedHdrTypes()) {
            if (type == Display.HdrCapabilities.HDR_TYPE_DOLBY_VISION) mask |= 8;
            if (type == Display.HdrCapabilities.HDR_TYPE_HDR10) mask |= 1;
            if (type == Display.HdrCapabilities.HDR_TYPE_HLG) mask |= 2;
            if (type == Display.HdrCapabilities.HDR_TYPE_HDR10_PLUS) mask |= 4;
        }
        return mask;
    }

    private static String getCodecForProfile(String mimeType, int profile) {
        return getVideoCodecForFormat(mimeType, profile, 0, 0, 0, 0);
    }

    private static final class VideoCandidate {
        final String name;
        final int rank;
        VideoCandidate(String name, int rank) { this.name = name; this.rank = rank; }
    }

    // Native code requests successive candidates only after initialization fails.
    // Keep vendor enumeration order within each rank; do not blacklist names.
    private static String getVideoCodecForFormat(String mimeType, int profile,
            int width, int height, double frameRate, int index) {
        if (log.isDebugEnabled()) log.debug("getVideoCodecForFormat: mimeType={} profile={} candidate={}", mimeType, profile, index);
        if (Build.VERSION.SDK_INT < 27 || index < 0 || index >= 16) return null;
        boolean dovi = "video/dolby-vision".equalsIgnoreCase(mimeType);
        boolean force = dovi && doViMode == DOVI_MODE_FORCE;
        List<VideoCandidate> candidates = new ArrayList<>();
        try {
            for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.ALL_CODECS).getCodecInfos()) {
                try {
                    if (!isCodecInfoSupported(info, mimeType, false)) continue;
                    if (Build.VERSION.SDK_INT >= 29 && info.isAlias()) continue;
                    MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(mimeType);
                    if (caps.isFeatureRequired(MediaCodecInfo.CodecCapabilities.FEATURE_SecurePlayback)
                            || caps.isFeatureRequired(MediaCodecInfo.CodecCapabilities.FEATURE_TunneledPlayback)) continue;
                    boolean advertised = caps.profileLevels != null && caps.profileLevels.length > 0;
                    boolean match = profile == 0;
                    if (advertised) {
                        for (MediaCodecInfo.CodecProfileLevel level : caps.profileLevels) {
                            if (log.isDebugEnabled()) log.debug("getVideoCodecForFormat: codec={} profile={} level={}", info.getName(), level.profile, level.level);
                            if (level.profile == profile) match = true;
                        }
                    }
                    int sizeSupport = 0; // unknown
                    MediaCodecInfo.VideoCapabilities video = caps.getVideoCapabilities();
                    if (video != null && width > 0 && height > 0) {
                        try {
                            // Android recommends flooring fractional frame rates for this query.
                            boolean fits = frameRate >= 1 && Double.isFinite(frameRate)
                                    ? video.areSizeAndRateSupported(width, height, Math.floor(frameRate))
                                    : video.isSizeSupported(width, height);
                            sizeSupport = fits ? 1 : -1;
                        } catch (IllegalArgumentException e) {
                            log.debug("Incomplete video capabilities for {}", info.getName());
                        }
                    }
                    int rank = VideoCodecSelection.rank(dovi, force, advertised, match, sizeSupport);
                    if (rank >= 0) candidates.add(new VideoCandidate(info.getName(), rank));
                } catch (RuntimeException e) {
                    log.warn("Cannot inspect video codec {}", info.getName(), e);
                }
            }
        } catch (RuntimeException e) {
            log.warn("Cannot enumerate video codecs", e);
            return null;
        }
        candidates.sort(Comparator.comparingInt(candidate -> candidate.rank));
        if (index >= candidates.size()) return null;
        VideoCandidate chosen = candidates.get(index);
        if (force && chosen.rank >= 3 && log.isDebugEnabled()) {
            log.debug("getVideoCodecForFormat: forcing Dolby Vision codec {} without an advertised profile match", chosen.name);
        }
        log.debug("Video decoder candidate {}: {} profile={} size={}x{} rate={} rank={}",
                index, chosen.name, profile, width, height, frameRate, chosen.rank);
        return chosen.name;
    }

	public static boolean isSwCodec(MediaCodecInfo codecInfo) {
		if (Build.VERSION.SDK_INT >= 29) {
			return codecInfo.isSoftwareOnly();
		} else {
			return codecInfo.getName().startsWith("OMX.google") ||
					codecInfo.getName().toLowerCase(Locale.ROOT).contains("sw") ||
					codecInfo.getName().toLowerCase(Locale.ROOT).startsWith("c2.android");
		}
	}

	private static boolean isCodecInfoSupported(MediaCodecInfo codecInfo, String codecType, boolean allowSwCodec) {
		if (log.isTraceEnabled()) log.trace("isCodecInfoSupported: isDoViDisabled={} allowSwCodec={} isEncoder={}", isDoViDisabled, allowSwCodec, codecInfo.isEncoder());
		if (codecInfo.isEncoder() || (!allowSwCodec && isSwCodec(codecInfo))) {
			if (log.isTraceEnabled()) log.trace("isCodecTypeSupported: codecInfo.getName {} not supported (isEncoder,swCodecs)", codecInfo.getName());
			return false;
		}
		String[] types = codecInfo.getSupportedTypes();
		if (log.isTraceEnabled()) log.trace("isCodecTypeSupported: looking for codecType {}, codecInfo.getName {}, supported types {}", codecType, codecInfo.getName(), Arrays.toString(types));
		for (String type : types) {
			if (type.equalsIgnoreCase(codecType)) {
				if (log.isTraceEnabled()) log.trace("isCodecTypeSupported: codecInfo.getName {} matching {}", codecInfo.getName(), codecType);
				if (type.equalsIgnoreCase("video/dolby-vision") && isDoViDisabled) {
					if (log.isDebugEnabled()) log.debug("isCodecTypeSupported: rejecting codecInfo.getName {} because dolby vision disabled", codecInfo.getName());
					return false;
				} else {
					if (log.isDebugEnabled()) log.debug("isCodecTypeSupported: validating codecInfo.getName {}", codecInfo.getName());
					return true;
				}
			}
		}
		return false;
	}



	
	private static final class Api32 {
		private static int getSpatializerCapabilities(AudioManager audioManager) {
			Spatializer spatializer = audioManager.getSpatializer();
			if (spatializer == null) {
				return 0;
			}
			int capabilities = 0;
			if (spatializer.getImmersiveAudioLevel() != Spatializer.SPATIALIZER_IMMERSIVE_LEVEL_NONE) {
				capabilities |= SPATIALIZER_CAP_SUPPORTED;
			}
			if (spatializer.isAvailable()) {
				capabilities |= SPATIALIZER_CAP_AVAILABLE;
			}
			if (spatializer.isEnabled()) {
				capabilities |= SPATIALIZER_CAP_ENABLED;
			}
			AudioAttributes audioAttributes = new AudioAttributes.Builder()
					.setUsage(AudioAttributes.USAGE_MEDIA)
					.setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
					.build();
			AudioFormat format51 = new AudioFormat.Builder()
					.setEncoding(AudioFormat.ENCODING_PCM_16BIT)
					.setSampleRate(48000)
					.setChannelMask(AudioFormat.CHANNEL_OUT_5POINT1)
					.build();
			if (spatializer.canBeSpatialized(audioAttributes, format51)) {
				capabilities |= SPATIALIZER_CAP_CAN_SPATIALIZE_5_1;
			}
			AudioFormat format71 = new AudioFormat.Builder()
					.setEncoding(AudioFormat.ENCODING_PCM_16BIT)
					.setSampleRate(48000)
					.setChannelMask(AudioFormat.CHANNEL_OUT_7POINT1_SURROUND)
					.build();
			if (spatializer.canBeSpatialized(audioAttributes, format71)) {
				capabilities |= SPATIALIZER_CAP_CAN_SPATIALIZE_7_1;
			}
			return capabilities;
		}
	}

}
