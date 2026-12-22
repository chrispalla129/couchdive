package org.webrtc;

/** Also takes software decoders, because emulators have no others and WebRTC crashes without any. */
public final class AnyDecoderFactory extends MediaCodecVideoDecoderFactory {
    public AnyDecoderFactory(EglBase.Context context) { super(context, info -> true); }
}
