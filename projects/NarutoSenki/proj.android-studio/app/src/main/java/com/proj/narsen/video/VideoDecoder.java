package com.proj.narsen.video;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;

/**
 * The picture of a video: MediaExtractor -> MediaCodec -> Surface (the player's
 * SurfaceTexture), on a thread of its own.
 *
 * It paces the frames itself: an output buffer is released to the surface ("rendered")
 * when the player's clock (the audio position) has reached its time, and dropped if it is
 * more than a frame late. The GL thread only has to latch what arrives.
 *
 * Seeking is frame-accurate: seek the extractor to the sync frame before the target, read
 * the sample times from there to find which frame is on screen at the target (the last one
 * that does not start after it), flush, decode forward, drop everything before that frame
 * and render it. The time is known up front so that no decoded picture has to be held back
 * to look ahead: a hardware decoder with few output buffers (OMX.hisi on Kirin phones, in
 * static buffer mode) starves if the player keeps one, and then no picture ever shows.
 */
final class VideoDecoder implements Runnable
{
	private static final String TAG = "VideoDecoder";
	private static final long PRESENT_LEAD_US = 5000;

	// If the decoder has produced nothing visible after this long, it is replaced by a
	// software decoder. Some hardware decoders (e.g. OMX.hisi on Huawei Kirin phones) accept
	// the stream and play the sound but never put a picture on the surface.
	private static final long STALL_LIMIT_NS = 2000000000L;

	// Decoder diagnostics are logged as errors on purpose: that is the level that survives
	// in an errors-only logcat capture. Set to false once the device problem is understood.
	private static final boolean DIAG = true;

	private final VideoPlayerCore core;
	private final MediaExtractor extractor;
	private final MediaFormat format;
	private final String mime;
	private final long frameDurationUs;

	private Surface surface;
	private volatile MediaCodec codec;
	private boolean triedSoftware;
	private long decoderStartedNs;
	private int outputFrames;      // pictures the decoder produced
	private int renderedFrames;    // pictures sent to the surface
	private long firstRenderNs;
	private Thread thread;
	private Thread watchdog;
	private volatile boolean stop;

	// Some hardware decoders hang inside a call (a flush racing the output format change, say)
	// instead of failing. The decoder thread marks the codec and extractor calls it is in, and a
	// watchdog thread replaces a decoder that has been stuck in one for too long.
	private static final long HANG_LIMIT_NS = 3000000000L;
	private static final long JOIN_LIMIT_MS = 2000;
	private volatile long nativeSinceNs;   // 0 when the decoder thread is not in such a call
	private volatile String phase = "idle";
	private volatile boolean recovering;   // the watchdog released a stuck codec: start a new one
	private int queuedInputs;              // inputs queued since the codec was started or flushed

	VideoDecoder(VideoPlayerCore core, MediaExtractor extractor, MediaFormat format)
	{
		this.core = core;
		this.extractor = extractor;
		this.format = format;
		this.mime = format.getString(MediaFormat.KEY_MIME);

		long duration = 33333;
		try
		{
			int rate = format.getInteger(MediaFormat.KEY_FRAME_RATE);
			if (rate > 0)
				duration = 1000000L / rate;
		}
		catch (Exception ignored)
		{
			// absent, or a float on this device: 30 fps is a good enough guess for dropping
		}
		frameDurationUs = duration;
	}

	/** @return null on success, else why the decoder cannot be started. */
	String start(Surface surface)
	{
		this.surface = surface;

		String firstError;
		try
		{
			codec = MediaCodec.createDecoderByType(mime);
			diag("decoder: " + codec.getName() + " for " + mime);
			codec.configure(format, surface, null, 0);
			codec.start();
		}
		catch (Exception e)
		{
			firstError = e.toString();
			releaseCodec();
			diag("default decoder failed: " + firstError);

			// the preferred decoder is broken: try a software one before giving up
			try
			{
				startSoftware();
			}
			catch (Exception second)
			{
				releaseCodec();
				return "cannot start the video decoder for " + mime + ": " + firstError
					+ " (software decoder: " + second + ")";
			}
		}

		decoderStartedNs = System.nanoTime();
		thread = new Thread(this, "VideoDecoder");
		thread.start();

		watchdog = new Thread(new Runnable()
		{
			@Override
			public void run()
			{
				watch();
			}
		}, "VideoDecoderWatchdog");
		watchdog.setDaemon(true);
		watchdog.start();
		return null;
	}

	/** Starts a software decoder for the mime on the surface. Throws if there is none or it fails. */
	private void startSoftware() throws Exception
	{
		triedSoftware = true;

		String name = findSoftwareDecoder(mime);
		if (name == null)
			throw new IllegalStateException("no software decoder for " + mime);

		diag("software decoder: " + name);
		codec = MediaCodec.createByCodecName(name);
		codec.configure(format, surface, null, 0);
		codec.start();
	}

	private static String findSoftwareDecoder(String mime)
	{
		try
		{
			for (MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos())
			{
				if (info.isEncoder())
					continue;

				String name = info.getName();
				if (!name.startsWith("OMX.google.") && !name.startsWith("c2.android."))
					continue;

				for (String type : info.getSupportedTypes())
				{
					if (type.equalsIgnoreCase(mime))
						return name;
				}
			}
		}
		catch (Exception e)
		{
			diag("cannot list the decoders: " + e);
		}
		return null;
	}

	private static void diag(String message)
	{
		if (DIAG)
			Log.e(TAG, message);
	}

	/**
	 * @return why the picture is not getting through, or null if it is (or it is too early to say).
	 * Two ways to fail: the decoder produces no picture at all, or its pictures never reach the
	 * SurfaceTexture (no onFrameAvailable).
	 */
	private String stallReason()
	{
		long now = System.nanoTime();

		if (outputFrames == 0)
		{
			if (now - decoderStartedNs > STALL_LIMIT_NS)
				return "no picture after " + (now - decoderStartedNs) / 1000000L + " ms";
		}
		else if (renderedFrames > 0 && core.framesAvailable() == 0)
		{
			if (now - firstRenderNs > STALL_LIMIT_NS)
				return renderedFrames + " pictures rendered, none arrived at the SurfaceTexture";
		}
		return null;
	}

	boolean isStopping()
	{
		return stop;
	}

	void shutdown()
	{
		stop = true;
		core.wake();

		if (watchdog != null)
		{
			watchdog.interrupt();
			watchdog = null;
		}

		if (thread != null)
		{
			Thread t = thread;
			thread = null;
			try
			{
				t.join(JOIN_LIMIT_MS);
			}
			catch (InterruptedException ignored)
			{
				Thread.currentThread().interrupt();
			}

			if (t.isAlive())
			{
				// stuck inside the decoder: do not hang the player (and the game) with it.
				// Releasing the codec makes the stuck call fail, and that ends the thread.
				diag("the decoder thread did not stop, it is in " + phase);
				final MediaCodec stuck = codec;
				codec = null;
				if (stuck != null)
				{
					Thread releaser = new Thread(new Runnable()
					{
						@Override
						public void run()
						{
							try
							{
								stuck.release();
							}
							catch (Exception ignored)
							{
							}
						}
					}, "VideoDecoderRelease");
					releaser.setDaemon(true);
					releaser.start();
				}
				return;
			}
		}

		releaseCodec();
	}

	private void enter(String what)
	{
		phase = what;
		nativeSinceNs = System.nanoTime();
	}

	private void leave()
	{
		nativeSinceNs = 0;
	}

	private void releaseBuffer(int index, boolean render)
	{
		enter("releaseOutputBuffer");
		codec.releaseOutputBuffer(index, render);
		leave();
	}

	/** Watches for a decoder thread that is stuck in a codec or extractor call. */
	private void watch()
	{
		while (!stop && !core.isClosed())
		{
			try
			{
				Thread.sleep(250);
			}
			catch (InterruptedException e)
			{
				return;
			}

			long since = nativeSinceNs;
			if (since == 0 || recovering || System.nanoTime() - since < HANG_LIMIT_NS)
				continue;

			diag("the decoder thread is stuck in " + phase + " for "
				+ (System.nanoTime() - since) / 1000000L + " ms (" + outputFrames + " pictures out, "
				+ queuedInputs + " inputs queued, software decoder: " + triedSoftware + ")");

			if (triedSoftware)
			{
				core.fail("the video decoder is stuck in " + phase);
				return;
			}

			// releasing the codec makes the stuck call throw: the decoder thread then recovers
			recovering = true;
			MediaCodec stuck = codec;
			if (stuck != null)
			{
				try
				{
					stuck.release();
				}
				catch (Exception ignored)
				{
				}
			}
		}
	}

	/** Replaces a codec that the watchdog found stuck (and released) with a software decoder. */
	private void recover() throws Exception
	{
		diag("replacing the stuck decoder with a software decoder");
		codec = null;
		startSoftware();
		decoderStartedNs = System.nanoTime();
		outputFrames = 0;
		renderedFrames = 0;
		queuedInputs = 0;
		leave();
		recovering = false;
	}

	private void releaseCodec()
	{
		if (codec != null)
		{
			try
			{
				codec.stop();
			}
			catch (Exception ignored)
			{
			}
			codec.release();
			codec = null;
		}
	}

	@Override
	public void run()
	{
		diag("decoder thread started");
		while (!stop && !core.isClosed())
		{
			try
			{
				loop();
				return;
			}
			catch (Exception e)
			{
				if (stop || core.isClosed())
					return;

				if (recovering)
				{
					try
					{
						recover();
						continue; // the loop starts over with a seek
					}
					catch (Exception second)
					{
						e = second;
					}
				}

				Log.e(TAG, "video stopped: " + e);
				core.fail("video decoding failed: " + e);
				return;
			}
		}
	}

	private void loop() throws Exception
	{
		final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
		int epoch = -1;            // not in sync with the player yet: the first thing is a seek
		boolean inputEos = false;
		boolean outputEos = false;
		boolean seeking = false;
		long targetUs = 0;
		long exactUs = 0;          // the time of the frame that is on screen at the target
		long lastEndUs = 0;

		{
			while (!stop && !core.isClosed())
			{
				int current = core.epoch();
				if (current != epoch)
				{
					epoch = current;
					targetUs = core.seekTargetUs();

					enter("seek");
					extractor.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
					exactUs = findTargetFrame(targetUs);
					leave();

					// a codec that has had no input has nothing to flush, and flushing it
					// right after start() is what some hardware decoders hang on
					if (queuedInputs > 0)
					{
						enter("flush");
						codec.flush(); // invalidates every buffer index
						leave();
					}
					queuedInputs = 0;
					if (outputFrames == 0)
						diag("seek to " + targetUs + ", the frame there is at " + exactUs);
					inputEos = false;
					outputEos = false;
					seeking = true;
				}

				if (!triedSoftware && !outputEos)
				{
					String reason = stallReason();
					if (reason != null)
					{
						diag("decoder stalled (" + reason + "), switching to the software decoder");
						releaseCodec();
						startSoftware();
						decoderStartedNs = System.nanoTime();
						outputFrames = 0;
						renderedFrames = 0;
						queuedInputs = 0;
						epoch = -1; // everything the old decoder held is gone: seek again
						continue;
					}
				}

				if (outputEos)
				{
					core.sleepMs(10);
					continue;
				}

				// feed
				enter("feed");
				for (int i = 0; i < 4 && !inputEos; ++i)
				{
					int in = codec.dequeueInputBuffer(0);
					if (in < 0)
						break;

					ByteBuffer buffer = codec.getInputBuffer(in);
					int size = extractor.readSampleData(buffer, 0);
					if (size < 0)
					{
						codec.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
						inputEos = true;
					}
					else
					{
						codec.queueInputBuffer(in, 0, size, extractor.getSampleTime(), 0);
						if (queuedInputs++ == 0 && outputFrames == 0)
							diag("first input queued, " + size + " bytes");
						extractor.advance();
					}
				}
				leave();

				// drain
				enter("dequeueOutputBuffer");
				int out = codec.dequeueOutputBuffer(info, 5000);
				leave();
				if (out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED)
					diag("output format: " + codec.getOutputFormat());
				if (out < 0)
					continue; // nothing yet, or the output format changed (the surface copes)

				boolean eos = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
				boolean picture = info.size > 0 || !eos;
				if (picture)
				{
					if (outputFrames == 0)
						diag("first picture from the decoder, pts " + info.presentationTimeUs);
					++outputFrames;
				}
				long pts = info.presentationTimeUs;

				if (!picture)
				{
					releaseBuffer(out, false);
				}
				else if (seeking)
				{
					if (pts < exactUs)
					{
						releaseBuffer(out, false); // before the frame at the target
					}
					else
					{
						// the frame at the target (or, if the decoder lost it, the first after it)
						if (!showSeekFrame(out, pts, epoch))
							continue;
						seeking = false;
						lastEndUs = pts + frameDurationUs;
					}
				}
				else
				{
					if (present(out, pts, epoch))
						lastEndUs = pts + frameDurationUs;
				}

				if (eos)
				{
					if (seeking)
					{
						// no frame at or after the target came out
						core.videoSeekNoFrame(epoch);
						seeking = false;
					}
					core.videoEnded(epoch, lastEndUs);
					outputEos = true;
				}
			}
		}
	}

	/**
	 * Reads the sample times from the sync sample the extractor is at and returns the time of
	 * the frame that is on screen at targetUs: the latest one not after it, or, if the target
	 * is before every frame, the first. Leaves the extractor at the sync sample again.
	 * Sample times are in presentation order per sample, but they come in decode order, so it
	 * reads a few frames past the target to cover reordering (B-frames).
	 */
	private long findTargetFrame(long targetUs)
	{
		long first = extractor.getSampleTime();
		if (first < 0)
			return targetUs;

		final long limit = targetUs + 10 * frameDurationUs;
		long best = -1;
		long min = first;
		long t = first;
		for (int n = 0; t >= 0 && n < 5000; ++n)
		{
			if (t <= targetUs)
				best = Math.max(best, t);
			else if (t > limit)
				break;
			min = Math.min(min, t);

			if (!extractor.advance())
				break;
			t = extractor.getSampleTime();
		}

		extractor.seekTo(targetUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
		return best >= 0 ? best : min;
	}

	/**
	 * Renders the frame at the seek target and waits until the GL thread has picked it up
	 * (the player commits the seek then). Frames after it must not reach the surface
	 * before that, or the picture the GL thread latches would be the wrong one.
	 *
	 * @return false if a newer seek (or closing) took over meanwhile
	 */
	private boolean showSeekFrame(int index, long pts, int epoch)
	{
		core.videoSeekFrame(epoch, pts * 1000L);
		releaseBuffer(index, true);
		noteRendered();
		return core.awaitSeekCommit(epoch, this);
	}

	/** Shows an output buffer when its time has come. @return false if a seek took over. */
	private boolean present(int index, long pts, int epoch)
	{
		while (!stop && core.epoch() == epoch)
		{
			// A frame goes out a little early to make up for scheduling, but only while time
			// is passing: a paused video must not show a frame that is ahead of its position.
			long lead = core.clockRunning() ? PRESENT_LEAD_US : 0;
			long delta = pts - core.clockUs();
			if (delta <= lead)
				break;

			core.sleepMs(Math.min(delta / 1000, 8));
		}

		if (stop || core.epoch() != epoch)
		{
			releaseBuffer(index, false);
			return false;
		}

		boolean late = core.clockUs() - pts > frameDurationUs;
		releaseBuffer(index, !late);
		if (!late)
			noteRendered();
		return true;
	}

	private void noteRendered()
	{
		if (renderedFrames++ == 0)
			firstRenderNs = System.nanoTime();
	}
}
