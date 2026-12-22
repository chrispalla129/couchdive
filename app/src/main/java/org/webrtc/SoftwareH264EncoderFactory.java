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
    private static final int I420 = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar;
    private final EglBase14.Context context;
    private final String name;
    private final int layout;

    private SoftwareH264EncoderFactory(EglBase14.Context context, String name, int layout) {
        this.context = context;
        this.name = name;
        this.layout = layout;
    }

    /** Returns null when no encoder takes both screen-capture textures and plain frames. */
    public static SoftwareH264EncoderFactory find(EglBase.Context context) {
        if (!(context instanceof EglBase14.Context)) return null;
        SoftwareH264EncoderFactory older = null;
        for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
            if (!info.isEncoder() || !Arrays.asList(info.getSupportedTypes()).contains("video/avc")) continue;
            // Android 11 and 12 can still have this encoder's older version, which doesn't say it's software.
            // On Android 12 it fails on NV12 frames.
            boolean old = info.getName().startsWith("OMX.google.");
            if (!old && !info.isSoftwareOnly()) continue;
            int layout = old ? I420 : NV12;
            boolean surface = false, plain = false;
            for (int c : info.getCapabilitiesForType("video/avc").colorFormats) { surface |= c == SURFACE; plain |= c == layout; }
            if (!surface || !plain) continue;
            SoftwareH264EncoderFactory found = new SoftwareH264EncoderFactory((EglBase14.Context) context, info.getName(), layout);
            if (!old) return found;
            older = found;
        }
        return older;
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
            SURFACE, layout, info.getParams(), 3600, 0, new BaseBitrateAdjuster(), context);
    }
}
