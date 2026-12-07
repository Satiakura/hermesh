package ai.hermesh.android;

import android.graphics.ImageFormat;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;

import java.io.ByteArrayOutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Uses synthetic I_PCM pixels only: no screen capture, network, or remote machine. */
final class ScreenCodecTests {
    static final int WIDTH = 192, HEIGHT = 144;
    private static final byte[] DELTA = {0, 0, 1, 0x41, (byte) 0x80};

    private ScreenCodecTests() {}

    static void run() throws Exception {
        checkFraming();
        HandlerThread consumer = new HandlerThread("fixture-screen-surface");
        consumer.start();
        CountDownLatch key = new CountDownLatch(1), requests = new CountDownLatch(2);
        CountDownLatch output = new CountDownLatch(1), image = new CountDownLatch(1);
        AtomicReference<String> failure = new AtomicReference<>();
        AtomicReference<AvcAccessUnit.Size> size = new AtomicReference<>();
        try (ImageReader display = ImageReader.newInstance(WIDTH, HEIGHT, ImageFormat.PRIVATE, 3);
             ScreenDecoder decoder = new ScreenDecoder(new ScreenDecoder.Listener() {
                 @Override public void onNeedsKeyframe() {
                     key.countDown();
                     requests.countDown();
                 }
                 @Override public void onVideoSize(int width, int height) { size.set(new AvcAccessUnit.Size(width, height)); }
                 @Override public void onFirstFrame() { output.countDown(); }
                 @Override public void onDecodeError(String message) {
                     failure.set(message);
                     output.countDown();
                 }
             })) {
            display.setOnImageAvailableListener(reader -> {
                try (Image frame = reader.acquireLatestImage()) {
                    if (frame != null) image.countDown();
                }
            }, new Handler(consumer.getLooper()));
            decoder.setSurface(display.getSurface());
            require(key.await(4, TimeUnit.SECONDS), "attach asks for a keyframe");
            decoder.frame(false, DELTA); // an undecodable delta cannot precede the IDR
            decoder.frame(true, new byte[]{0, 0, 0, 1, 0x65, (byte) 0x80});
            require(requests.await(4, TimeUnit.SECONDS), "recover from a keyframe without usable headers");
            decoder.frame(true, keyframe(WIDTH, HEIGHT));
            require(output.await(8, TimeUnit.SECONDS), "hardware/software AVC produced no output");
            require(failure.get() == null, "MediaCodec reported: " + failure.get());
            require(image.await(4, TimeUnit.SECONDS), "codec must render to the supplied surface");
            require(new AvcAccessUnit.Size(WIDTH, HEIGHT).equals(size.get()), "rendered dimensions match the fixture");
            decoder.setSurface(null);
        } finally {
            consumer.quitSafely();
        }
    }

    private static void checkFraming() {
        AvcAccessUnit.Frame idr = AvcAccessUnit.inspect(keyframe(WIDTH, HEIGHT));
        require(idr != null && idr.picture() && idr.idr(), "mixed three/four-byte Annex B start codes");
        require(idr.headers() != null && idr.headers().size().equals(new AvcAccessUnit.Size(WIDTH, HEIGHT)),
                "baseline stream exposes its actual size");
        require(idr.headers().sps()[3] == 1 && idr.headers().pps()[3] == 1, "both CSD buffers use four-byte start codes");
        require(idr.payloadStart() == sps(WIDTH, HEIGHT, 0, false).length + pps().length,
                "Codec CSD is separate from the first IDR's media payload");
        AvcAccessUnit.Frame high = AvcAccessUnit.inspect(join(sps(1920, 1088, 4, true), pps(), new byte[]{0, 0, 1, 0x65, (byte) 0x80}));
        require(high != null && high.headers().size().equals(new AvcAccessUnit.Size(1920, 1080)),
                "high-profile SPS reports the visible crop");
        require(!AvcAccessUnit.same(idr.headers(), high.headers()), "parameter changes trigger decoder reconfiguration");
        AvcAccessUnit.Frame delta = AvcAccessUnit.inspect(DELTA);
        require(delta.picture() && !delta.idr() && delta.headers() == null, "a delta cannot configure a new decoder");
        require(AvcAccessUnit.inspect(new byte[]{0, 0, 0, 2, 0x65, (byte) 0x80}) == null, "reject AVCC lengths");
        require(AvcAccessUnit.inspect(new byte[]{0, 0, 1, 0x67, 7}) == null, "reject a truncated SPS");
        require(AvcAccessUnit.inspect(join(sps(8192, 8192, 0, false), pps())) == null, "reject oversized coded pictures");
    }

    static byte[] keyframe(int width, int height) {
        Bits slice = new Bits();
        slice.ue(0); // first macroblock
        slice.ue(2); // intra slice
        slice.ue(0); // PPS
        slice.write(0, 4); // frame_num
        slice.ue(0); // idr_pic_id
        slice.write(0, 2); // reference picture marking
        slice.ue(0); // slice_qp_delta
        slice.ue(1); // disable deblocking
        for (int mb = 0; mb < width * height / 256; mb++) {
            slice.ue(25); // I_PCM
            slice.align();
            for (int i = 0; i < 384; i++) slice.write(i < 256 ? 72 + (mb % 8) * 12 : 128, 8);
        }
        return join(sps(width, height, 0, false), pps(), slice.nal(0x65, true));
    }

    private static byte[] sps(int width, int height, int cropBottom, boolean high) {
        Bits sps = new Bits();
        sps.write(high ? 100 : 66, 8); // High or Baseline
        sps.write(high ? 0 : 0xc0, 8); // constrained baseline for the rendered fixture
        sps.write(high ? 41 : 30, 8);
        sps.ue(0); // SPS
        if (high) {
            sps.ue(1); // 4:2:0
            sps.ue(0);
            sps.ue(0);
            sps.write(0, 2);
        }
        sps.ue(0); // four-bit frame numbers
        sps.ue(2); // POC type
        sps.ue(1); // references
        sps.write(0, 1); // no frame number gaps
        sps.ue(width / 16 - 1);
        sps.ue(height / 16 - 1);
        sps.write(3, 2); // frame only, direct 8x8
        sps.write(cropBottom == 0 ? 0 : 1, 1);
        if (cropBottom != 0) {
            sps.ue(0); sps.ue(0); sps.ue(0); sps.ue(cropBottom);
        }
        sps.write(1, 1); // VUI
        sps.write(0, 8); // no colour/timing/HRD fields
        sps.write(3, 2); // bitstream restrictions, motion vectors across edges
        sps.ue(2); sps.ue(1);
        sps.ue(10); sps.ue(10);
        sps.ue(0); // no reordered output
        sps.ue(1); // one decoded frame in buffer
        return sps.nal(0x67, true);
    }

    private static byte[] pps() {
        Bits pps = new Bits();
        pps.ue(0); pps.ue(0);
        pps.write(0, 2); // CAVLC, no field order count
        pps.ue(0); pps.ue(0); pps.ue(0);
        pps.write(0, 3); // no weighted predictions
        pps.ue(0); pps.ue(0); pps.ue(0);
        pps.write(4, 3); // deblocking parameters present
        return pps.nal(0x68, false);
    }

    private static byte[] join(byte[]... arrays) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (byte[] array : arrays) out.write(array, 0, array.length);
        return out.toByteArray();
    }

    private static final class Bits {
        final ByteArrayOutputStream raw = new ByteArrayOutputStream();
        int bit, current;

        void write(int value, int width) {
            for (int shift = width - 1; shift >= 0; shift--) {
                current = (current << 1) | ((value >> shift) & 1);
                if (++bit == 8) {
                    raw.write(current);
                    bit = current = 0;
                }
            }
        }

        void ue(int value) {
            int exponent = 31 - Integer.numberOfLeadingZeros(value + 1);
            write(0, exponent);
            write(value + 1, exponent + 1);
        }

        void align() { if (bit != 0) write(0, 8 - bit); }

        byte[] nal(int header, boolean longStart) {
            write(1, 1);
            align();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (longStart) out.write(0);
            out.write(0); out.write(0); out.write(1); out.write(header);
            int zeros = 0;
            for (byte b : raw.toByteArray()) {
                int value = b & 255;
                if (zeros == 2 && value <= 3) {
                    out.write(3);
                    zeros = 0;
                }
                out.write(value);
                zeros = value == 0 ? zeros + 1 : 0;
            }
            return out.toByteArray();
        }
    }

    public static void main(String[] args) { checkFraming(); }

    private static void require(boolean condition, String evidence) {
        if (!condition) throw new AssertionError("Remote screen codec: " + evidence);
    }
}
