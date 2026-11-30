package android.media;
public class MediaCodecList {
	public static final int REGULAR_CODECS = 0;
	public static volatile boolean supported = true;
	public MediaCodecList(int kind) {}
	public MediaCodecInfo[] getCodecInfos() {
		return new MediaCodecInfo[] { new MediaCodecInfo() {
			@Override public String getName() { return "OMX.google.h264.decoder"; }
			@Override public String[] getSupportedTypes() { return new String[] { "video/avc" }; }
		} };
	}
	public String findDecoderForFormat(MediaFormat f) { return supported ? "fake.decoder" : null; }
}
