package ai.hermesh.android;

import java.util.Arrays;

/** The complete Annex B access units sent by Hermesh's screen viewer. */
final class AvcAccessUnit {
    private static final int MAX_PARAMETER_SET = 16 * 1024;
    private static final int MAX_CODED_EDGE = 4096;
    private static final long MAX_CODED_PIXELS = 4096L * 2304;

    record Size(int width, int height) {}
    record Headers(byte[] sps, byte[] pps, Size size) {}
    record Frame(boolean picture, boolean idr, Headers headers, int payloadStart) {}

    private AvcAccessUnit() {}

    /** Extract only the bounded parameter sets; the codec gets the original access-unit bytes. */
    static Frame inspect(byte[] annexB) {
        int start = startCode(annexB, 0);
        for (int i = 0; i < start; i++) if (annexB[i] != 0) return null;
        if (start < 0) return null;
        byte[] sps = null, pps = null;
        boolean picture = false, idr = false;
        int payloadStart = 0;
        while (start >= 0) {
            int begin = start + 3;
            int next = startCode(annexB, begin);
            int end = next < 0 ? annexB.length : next;
            while (end > begin && annexB[end - 1] == 0) end--;
            if (end <= begin || (annexB[begin] & 0x80) != 0) return null;
            switch (annexB[begin] & 31) {
                case 1, 2, 3, 4 -> picture = true;
                case 5 -> { picture = true; idr = true; }
                case 7, 8 -> {
                    if (picture || end - begin <= 1 || end - begin > MAX_PARAMETER_SET) return null;
                    if ((annexB[begin] & 31) == 7) sps = csd(annexB, begin, end);
                    else pps = csd(annexB, begin, end);
                    payloadStart = end;
                }
                default -> { /* AUD and SEI stay in the original frame. */ }
            }
            start = next;
        }
        Size size = sps == null ? null : codedSize(sps);
        if (sps != null && size == null) return null;
        return new Frame(picture, idr, size == null || pps == null ? null : new Headers(sps, pps, size), payloadStart);
    }

    private static int startCode(byte[] data, int from) {
        for (int i = from; i + 2 < data.length; i++) {
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) return i;
        }
        return -1;
    }

    private static byte[] csd(byte[] frame, int start, int end) {
        byte[] nal = new byte[4 + end - start];
        nal[3] = 1; // MediaCodec parameter-set buffers use a four-byte Annex B delimiter.
        System.arraycopy(frame, start, nal, 4, end - start);
        return nal;
    }

    private static Size codedSize(byte[] sps) {
        byte[] rbsp = new byte[sps.length - 5]; // delimiter and NAL header
        int count = 0, zeros = 0;
        for (int i = 5; i < sps.length; i++) {
            int value = sps[i] & 255;
            if (zeros == 2 && value == 3) {
                if (i + 1 == sps.length || (sps[i + 1] & 255) > 3) return null;
                zeros = 0;
                continue;
            }
            rbsp[count++] = sps[i];
            zeros = value == 0 ? zeros + 1 : 0;
        }
        Bits bits = new Bits(rbsp, count);
        try {
            int profile = bits.read(8);
            bits.read(16); // constraints, level
            bits.ue();
            int chroma = 1;
            switch (profile) {
                case 44, 83, 86, 100, 110, 118, 122, 128, 134, 135, 138, 139, 144, 244 -> {
                    int chromaFormat = bits.ue();
                    if (chromaFormat > 3) return null;
                    chroma = chromaFormat == 3 && bits.flag() ? 0 : chromaFormat; // separate colour planes
                    bits.ue(); // bit_depth_luma_minus8
                    bits.ue(); // bit_depth_chroma_minus8
                    bits.flag();
                    if (bits.flag()) {
                        int lists = chromaFormat == 3 ? 12 : 8;
                        for (int i = 0; i < lists; i++) if (bits.flag()) skipScalingList(bits, i < 6 ? 16 : 64);
                    }
                }
                default -> { /* Baseline, Main and Extended have the default chroma format. */ }
            }
            bits.ue(); // log2_max_frame_num_minus4
            int order = bits.ue();
            if (order == 0) {
                bits.ue();
            } else if (order == 1) {
                bits.flag();
                bits.se();
                bits.se();
                int cycle = bits.ue();
                if (cycle > 255) return null;
                for (int i = 0; i < cycle; i++) bits.se();
            } else if (order != 2) {
                return null;
            }
            bits.ue(); // max_num_ref_frames
            bits.flag();
            long width = ((long) bits.ue() + 1) * 16;
            long height = ((long) bits.ue() + 1) * 16;
            boolean frameOnly = bits.flag();
            if (!frameOnly) {
                height *= 2;
                bits.flag();
            }
            if (width > MAX_CODED_EDGE || height > MAX_CODED_EDGE || width * height > MAX_CODED_PIXELS) return null;
            bits.flag();
            if (bits.flag()) {
                long horizontal = (long) bits.ue() + bits.ue();
                long vertical = (long) bits.ue() + bits.ue();
                width -= horizontal * ((chroma == 1 || chroma == 2) ? 2 : 1);
                height -= vertical * (chroma == 1 ? 2 : 1) * (frameOnly ? 1 : 2);
            }
            return width < 2 || height < 2 ? null : new Size((int) width, (int) height);
        } catch (IllegalArgumentException malformed) {
            return null;
        }
    }

    private static void skipScalingList(Bits bits, int count) {
        int previous = 8, next = 8;
        for (int i = 0; i < count; i++) {
            if (next != 0) next = (previous + bits.se()) & 255;
            if (next != 0) previous = next;
        }
    }

    static boolean same(Headers left, Headers right) {
        return left != null && right != null && left.size.equals(right.size)
                && Arrays.equals(left.sps, right.sps) && Arrays.equals(left.pps, right.pps);
    }

    private static final class Bits {
        final byte[] data;
        final int end;
        int bit;

        Bits(byte[] data, int count) {
            this.data = data;
            end = count * 8;
        }

        int read(int count) {
            if (bit + count > end) throw new IllegalArgumentException("Truncated SPS");
            int result = 0;
            for (int i = 0; i < count; i++, bit++) result = (result << 1) | ((data[bit / 8] >> (7 - bit % 8)) & 1);
            return result;
        }

        boolean flag() { return read(1) == 1; }

        int ue() {
            int zeros = 0;
            while (!flag()) if (++zeros > 29) throw new IllegalArgumentException("Oversized SPS value");
            return (1 << zeros) - 1 + read(zeros);
        }

        int se() {
            int code = ue();
            return (code & 1) == 0 ? -(code / 2) : (code + 1) / 2;
        }
    }
}
