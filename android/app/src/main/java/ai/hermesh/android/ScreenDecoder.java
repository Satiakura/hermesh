package ai.hermesh.android;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.ArrayDeque;

/** Decodes whole H.264 access units to a borrowed, locally owned Surface. */
final class ScreenDecoder implements AutoCloseable {
    static final int MAX_FRAME_BYTES = 4 * 1024 * 1024;
    private static final int MAX_PENDING_BYTES = 8 * 1024 * 1024;
    private static final int MAX_PENDING_FRAMES = 6;
    private static final long KEY_REQUEST_NS = 250_000_000L;
    private static final String AVC = MediaFormat.MIMETYPE_VIDEO_AVC;

    interface Listener {
        default void onFirstFrame() {}
        default void onVideoSize(int width, int height) {}
        default void onNeedsKeyframe() {}
        default void onDecodeError(String message) {}
    }

    private static final class Packet {
        final boolean key;
        final byte[] bytes;
        AvcAccessUnit.Frame info; // worker only

        Packet(boolean key, byte[] bytes) {
            this.key = key;
            this.bytes = bytes;
        }
    }

    private final Object gate = new Object();
    private final ArrayDeque<Packet> pending = new ArrayDeque<>();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final HandlerThread thread = new HandlerThread("hermesh-screen-decoder");
    private final Handler worker;
    private final Listener listener;
    private Surface surface;
    private int version, queuedBytes;
    private boolean waitingForKey = true, scheduled, forceKey, closed, failed;

    // Codec and its callbacks are confined to worker.
    private final ArrayDeque<Integer> inputs = new ArrayDeque<>();
    private MediaCodec codec;
    private AvcAccessUnit.Headers format;
    private int appliedVersion = -1, width, height;
    private long lastKeyRequest, lastPresentation;
    private Runnable delayedKeyRequest;
    private boolean firstFrame;

    ScreenDecoder(Listener listener) {
        this.listener = listener;
        thread.start();
        worker = new Handler(thread.getLooper());
    }

    /** Call on both surface creation and destruction. We own the codec, never the Surface. */
    void setSurface(Surface target) {
        synchronized (gate) {
            if (closed || surface == target) return;
            surface = target;
            resetLocked(true);
        }
    }

    /** Forget references from the previous connection and request a fresh IDR. */
    void reset() {
        synchronized (gate) {
            if (!closed) resetLocked(true);
        }
    }

    /** Owns the supplied immutable array until the worker queues or discards it. */
    void frame(boolean key, byte[] annexB) {
        synchronized (gate) {
            if (closed || failed || surface == null) return;
            boolean valid = annexB != null && annexB.length > 4 && annexB.length <= MAX_FRAME_BYTES;
            if (!valid || pending.size() >= MAX_PENDING_FRAMES || queuedBytes + annexB.length > MAX_PENDING_BYTES) {
                // P frames depend on earlier frames. A gap invalidates the whole chain.
                resetLocked(false);
                if (!valid) return;
            }
            if (waitingForKey && !key) {
                scheduleLocked();
                return;
            }
            waitingForKey = false;
            pending.addLast(new Packet(key, annexB));
            queuedBytes += annexB.length;
            scheduleLocked();
        }
    }

    private void resetLocked(boolean rearm) {
        version++;
        pending.clear();
        queuedBytes = 0;
        waitingForKey = true;
        if (rearm) {
            failed = false;
            forceKey = surface != null;
        }
        scheduleLocked();
    }

    private void scheduleLocked() {
        if (!scheduled && !closed) {
            scheduled = true;
            worker.post(this::pump);
        }
    }

    private void pump() {
        int epoch;
        Surface target;
        boolean requestImmediately;
        synchronized (gate) {
            scheduled = false;
            if (closed) return;
            epoch = version;
            target = failed ? null : surface;
            requestImmediately = forceKey;
            forceKey = false;
        }
        if (appliedVersion != epoch) {
            release();
            appliedVersion = epoch;
            firstFrame = false;
            width = height = 0;
        }
        if (target == null || !target.isValid()) return;
        if (requestImmediately) requestKeyframe(epoch, true);

        // Yield periodically so platform output callbacks do not wait behind incoming frames.
        for (int handled = 0; handled < MAX_PENDING_FRAMES; handled++) {
            Packet packet;
            synchronized (gate) {
                if (closed || version != epoch) return;
                packet = pending.peekFirst();
            }
            if (packet == null) {
                if (codec == null) requestKeyframe(epoch, false);
                return;
            }
            if (packet.info == null) packet.info = AvcAccessUnit.inspect(packet.bytes);
            AvcAccessUnit.Frame info = packet.info;
            if (info == null || (packet.key && (!info.idr() || info.headers() == null))
                    || (!packet.key && info.payloadStart() > 0)) {
                recover(epoch, null);
                return;
            }
            if (!info.picture()) {
                remove(epoch, packet);
                continue;
            }
            if (packet.key && (codec == null || !AvcAccessUnit.same(format, info.headers()))) {
                release();
                if (!current(epoch)) return;
                try {
                    configure(epoch, target, info.headers());
                } catch (Exception failure) {
                    recover(epoch, "This Android device could not start the H.264 screen decoder.");
                }
                return; // Async input callback will feed this same IDR after configuration.
            }
            if (codec == null) {
                recover(epoch, null);
                return;
            }
            Integer index = inputs.pollFirst();
            if (index == null) return;
            if (!remove(epoch, packet)) return;
            try {
                ByteBuffer input = codec.getInputBuffer(index);
                int size = packet.bytes.length - info.payloadStart();
                if (input == null || input.capacity() < size) {
                    recover(epoch, "The Android screen decoder cannot accept this video frame.");
                    return;
                }
                input.clear();
                // MediaCodec already queues csd-0/csd-1 after start().
                input.put(packet.bytes, info.payloadStart(), size);
                if (!current(epoch)) return;
                long pts = Math.max(System.nanoTime() / 1000L, lastPresentation + 1);
                lastPresentation = pts;
                codec.queueInputBuffer(index, 0, size, pts, info.idr() ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
            } catch (RuntimeException failure) {
                recover(epoch, null);
                return;
            }
        }
        synchronized (gate) {
            if (!pending.isEmpty()) scheduleLocked();
        }
    }

    private boolean remove(int epoch, Packet packet) {
        synchronized (gate) {
            if (closed || version != epoch || pending.peekFirst() != packet) return false;
            pending.removeFirst();
            queuedBytes -= packet.bytes.length;
            return true;
        }
    }

    private void configure(int epoch, Surface target, AvcAccessUnit.Headers headers) throws Exception {
        AvcAccessUnit.Size size = headers.size();
        MediaFormat requested = MediaFormat.createVideoFormat(AVC, size.width(), size.height());
        requested.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_FRAME_BYTES);
        requested.setByteBuffer("csd-0", ByteBuffer.wrap(headers.sps()));
        requested.setByteBuffer("csd-1", ByteBuffer.wrap(headers.pps()));
        String decoder = new MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(requested);
        if (decoder == null || !target.isValid()) throw new IllegalStateException("No suitable screen decoder");

        codec = MediaCodec.createByCodecName(decoder);
        format = headers;
        MediaCodecInfo.CodecCapabilities caps = codec.getCodecInfo().getCapabilitiesForType(AVC);
        if (caps.isFeatureSupported(MediaCodecInfo.CodecCapabilities.FEATURE_LowLatency)) {
            requested.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
        }
        codec.setCallback(new MediaCodec.Callback() {
            @Override public void onInputBufferAvailable(MediaCodec source, int index) {
                if (source != codec || !current(epoch)) return;
                inputs.addLast(index);
                synchronized (gate) { scheduleLocked(); }
            }

            @Override public void onOutputBufferAvailable(MediaCodec source, int index, MediaCodec.BufferInfo info) {
                if (source != codec) return;
                try {
                    boolean show;
                    synchronized (gate) {
                        // A SurfaceView's destruction exits this same gate before returning.
                        // Configure, stop and release of the codec itself stay off the UI thread.
                        show = !closed && version == epoch && surface == target && target.isValid()
                                && (info.flags & (MediaCodec.BUFFER_FLAG_END_OF_STREAM | MediaCodec.BUFFER_FLAG_CODEC_CONFIG)) == 0;
                        if (show) source.releaseOutputBuffer(index, System.nanoTime());
                    }
                    if (!show) source.releaseOutputBuffer(index, false);
                    else if (!firstFrame) {
                        firstFrame = true;
                        postEvent(epoch, listener::onFirstFrame);
                    }
                } catch (RuntimeException failure) {
                    recover(epoch, null);
                }
            }

            @Override public void onOutputFormatChanged(MediaCodec source, MediaFormat actual) {
                if (source != codec || !current(epoch)) return;
                try { reportOutputSize(epoch, actual); }
                catch (RuntimeException ignored) { /* Retain the validated SPS size. */ }
            }

            @Override public void onError(MediaCodec source, MediaCodec.CodecException error) {
                if (source == codec) recover(epoch,
                        error.isRecoverable() || error.isTransient() ? null : "The Android screen decoder stopped.");
            }
        }, worker);
        if (!current(epoch)) return;
        codec.configure(requested, target, null, 0);
        if (!current(epoch)) return;
        codec.start();
        reportSize(epoch, size.width(), size.height());
    }

    private void reportOutputSize(int epoch, MediaFormat format) {
        int codedWidth = format.getInteger(MediaFormat.KEY_WIDTH, width);
        int codedHeight = format.getInteger(MediaFormat.KEY_HEIGHT, height);
        int left = format.getInteger("crop-left", 0), top = format.getInteger("crop-top", 0);
        int right = format.getInteger("crop-right", codedWidth - 1), bottom = format.getInteger("crop-bottom", codedHeight - 1);
        if (left >= 0 && top >= 0 && right < codedWidth && bottom < codedHeight && left <= right && top <= bottom) {
            reportSize(epoch, right - left + 1, bottom - top + 1);
        }
    }

    private void reportSize(int epoch, int w, int h) {
        if (w <= 0 || h <= 0 || w > 4096 || h > 4096 || (w == width && h == height)) return;
        width = w;
        height = h;
        postEvent(epoch, () -> listener.onVideoSize(w, h));
    }

    private void requestKeyframe(int epoch, boolean force) {
        long now = System.nanoTime();
        long remaining = KEY_REQUEST_NS - (now - lastKeyRequest);
        if (!force && lastKeyRequest != 0 && remaining > 0) {
            // A static desktop may send nothing after a lost IDR. Retry once when the throttle expires.
            if (delayedKeyRequest == null) {
                delayedKeyRequest = () -> {
                    delayedKeyRequest = null;
                    if (codec == null && current(epoch)) requestKeyframe(epoch, false);
                };
                worker.postDelayed(delayedKeyRequest, (remaining + 999_999) / 1_000_000);
            }
            return;
        }
        cancelKeyRequest();
        lastKeyRequest = now;
        postEvent(epoch, listener::onNeedsKeyframe);
    }

    private void cancelKeyRequest() {
        if (delayedKeyRequest == null) return;
        worker.removeCallbacks(delayedKeyRequest);
        delayedKeyRequest = null;
    }

    private boolean current(int epoch) {
        synchronized (gate) { return !closed && version == epoch; }
    }

    private void postEvent(int epoch, Runnable call) {
        main.post(() -> {
            if (current(epoch)) call.run();
        });
    }

    private void recover(int epoch, String fatal) {
        release();
        synchronized (gate) {
            if (closed || version != epoch) return;
            if (fatal != null) failed = true;
            resetLocked(false);
            if (fatal != null) postEvent(version, () -> listener.onDecodeError(fatal));
        }
    }

    private void release() {
        cancelKeyRequest();
        MediaCodec old = codec;
        codec = null;
        format = null;
        inputs.clear();
        if (old != null) {
            try { old.release(); }
            catch (RuntimeException ignored) { /* The surface may already be gone. */ }
        }
    }

    @Override public void close() {
        synchronized (gate) {
            if (closed) return;
            closed = true;
            surface = null;
            pending.clear();
            queuedBytes = 0;
            worker.post(() -> {
                release();
                thread.quitSafely();
            });
        }
    }
}
