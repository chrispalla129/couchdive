package org.webrtc;

import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import java.util.ArrayList;
import java.util.Arrays;

/**
 * H.264 through Android's own software MediaCodec encoder (c2.android.avc.encoder).
 * WebRTC's HardwareVideoEncoderFactory only takes hardware encoders, and some TVs
 * (TCL's MediaTek mt5896 boards) expose none to apps. Lives in org.webrtc to reach
 * HardwareVideoEncoder's package-private helpers; the encoder itself works with any MediaCodec.
 */
public final class SoftwareH264EncoderFactory implements VideoEncoderFactory {
    private static final int SURFACE = MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface;
    private static final int NV12 = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar;
    private final EglBase14.Context context;
    private final String name;

    private SoftwareH264EncoderFactory(EglBase14.Context context, String name) {
        this.context = context;
        this.name = name;
    }

    /** Returns null when no encoder takes both screen-capture textures and NV12 frames. */
    public static SoftwareH264EncoderFactory find(EglBase.Context context) {
        if (!(context instanceof EglBase14.Context)) return null;
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!info.isEncoder() || !info.isSoftwareOnly() || !Arrays.asList(info.getSupportedTypes()).contains("video/avc")) continue;
            int[] colors = info.getCapabilitiesForType("video/avc").colorFormats;
            boolean surface = false, nv12 = false;
            for (int c : colors) { surface |= c == SURFACE; nv12 |= c == NV12; }
            if (surface && nv12) return new SoftwareH264EncoderFactory((EglBase14.Context) context, info.getName());
        }
        return null;
    }

    @Override public VideoCodecInfo[] getSupportedCodecs() {
        // Constrained Baseline, the profile WebRTC's hardware factory also offers by default.
        return new VideoCodecInfo[] {new VideoCodecInfo("H264",
            MediaCodecUtils.getCodecProperties(VideoCodecMimeType.H264, false), new ArrayList<>())};
    }

    @Override public VideoEncoder createEncoder(VideoCodecInfo info) {
        if (!"H264".equals(info.getName())) return null;
        // Same settings HardwareVideoEncoderFactory uses for H.264: hourly key frames, no forced interval.
        return new HardwareVideoEncoder(new MediaCodecWrapperFactoryImpl(), name, VideoCodecMimeType.H264,
            SURFACE, NV12, info.getParams(), 3600, 0, new BaseBitrateAdjuster(), context);
    }
}
