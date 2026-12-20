package com.tuwa.pc.data;

import java.io.ByteArrayOutputStream;

/**
 * 从解密后的原始音频字节中定位并重组可播放 MP3（从安卓端移植）。
 *
 * <p>固件里 .hd 音频块常常缺少标准 Info/LAME 首帧，且头部可能夹带非帧数据。
 * 本类先在前 2000B 内找「连续两个合法帧头」锁定起点，再逐帧拷贝并重同步，
 * 最后合成一个 LAME Info 首帧，使播放器能正确识别时长。
 */
public final class Mp3Extractor {

    public static final Mp3Extractor INSTANCE = new Mp3Extractor();

    private static final int[] BITRATES = {0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0};
    private static final int[] SAMPLERATES = {44100, 48000, 32000, 0};

    private Mp3Extractor() {}

    public static final class Mp3FrameHeader {
        private final int versionId, layer, bitrate, sampleRate, frameSize, padding, channelMode;
        private final boolean mono;
        private final byte[] headerBytes;

        public Mp3FrameHeader(int versionId, int layer, int bitrate, int sampleRate, int frameSize,
                              int padding, int channelMode, boolean mono, byte[] headerBytes) {
            this.versionId = versionId; this.layer = layer; this.bitrate = bitrate;
            this.sampleRate = sampleRate; this.frameSize = frameSize; this.padding = padding;
            this.channelMode = channelMode; this.mono = mono; this.headerBytes = headerBytes;
        }
        public int getVersionId() { return versionId; }
        public int getLayer() { return layer; }
        public int getBitrate() { return bitrate; }
        public int getSampleRate() { return sampleRate; }
        public int getFrameSize() { return frameSize; }
        public int getPadding() { return padding; }
        public int getChannelMode() { return channelMode; }
        public boolean isMono() { return mono; }
        public byte[] getHeaderBytes() { return headerBytes; }
    }

    public static final class Mp3Result {
        private final byte[] mp3;
        private final Mp3FrameHeader header;
        private final int frameCount, realFrames, skippedBytes, startOffset;
        private final double durationSec;

        public Mp3Result(byte[] mp3, Mp3FrameHeader header, int frameCount, int realFrames,
                         int skippedBytes, int startOffset, double durationSec) {
            this.mp3 = mp3; this.header = header; this.frameCount = frameCount;
            this.realFrames = realFrames; this.skippedBytes = skippedBytes;
            this.startOffset = startOffset; this.durationSec = durationSec;
        }
        public byte[] getMp3() { return mp3; }
        public Mp3FrameHeader getHeader() { return header; }
        public int getFrameCount() { return frameCount; }
        public int getRealFrames() { return realFrames; }
        public int getSkippedBytes() { return skippedBytes; }
        public int getStartOffset() { return startOffset; }
        public double getDurationSec() { return durationSec; }
    }

    private static final class FrameHit {
        final int offset; final Mp3FrameHeader header;
        FrameHit(int offset, Mp3FrameHeader header) { this.offset = offset; this.header = header; }
    }

    private static final class LameInfo {
        final byte[] fakeFrame; final int totalBytes, totalFrames;
        LameInfo(byte[] fakeFrame, int totalBytes, int totalFrames) {
            this.fakeFrame = fakeFrame; this.totalBytes = totalBytes; this.totalFrames = totalFrames;
        }
    }

    public Mp3Result extract(byte[] raw) {
        if (raw == null || raw.length < 8) return null;
        FrameHit first = findFirstFrame(raw);
        if (first == null) return null;

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int i = first.offset;
        int skipped = 0, okFrames = 0;
        Mp3FrameHeader base = first.header;

        while (i + 4 <= raw.length) {
            Mp3FrameHeader h = parseFrameHeader(raw, i);
            if (h == null) {
                int re = resync(raw, i);
                if (re < 0) break;
                skipped += re - i;
                i = re;
                h = parseFrameHeader(raw, i);
                if (h == null) break;
            }
            if (h.getSampleRate() != base.getSampleRate()) {
                int re = resync(raw, i);
                if (re < 0) break;
                skipped += re - i;
                i = re;
            } else {
                if (h.getFrameSize() + i > raw.length) break;
                out.write(raw, i, h.getFrameSize());
                okFrames++;
                i += h.getFrameSize();
            }
        }
        if (okFrames == 0) return null;

        int payloadBytes = out.size();
        LameInfo lame = buildLameInfo(base, okFrames, payloadBytes);
        byte[] finalOut = new byte[lame.fakeFrame.length + payloadBytes];
        System.arraycopy(lame.fakeFrame, 0, finalOut, 0, lame.fakeFrame.length);
        byte[] payload = out.toByteArray();
        System.arraycopy(payload, 0, finalOut, lame.fakeFrame.length, payloadBytes);

        double duration = lame.totalFrames * 1152.0 / base.getSampleRate();
        return new Mp3Result(finalOut, base, lame.totalFrames, okFrames,
                skipped, first.offset, duration);
    }

    private FrameHit findFirstFrame(byte[] raw) {
        // ID3 标签可能很大（实测带封面/APIC 的标签超过 2KB），
        // 因此不能只在前 2000 字节里找帧，改为扫描整个缓冲区。
        int limit = raw.length - 8;
        for (int i = 0; i < limit; i++) {
            Mp3FrameHeader h = validFramePair(raw, i);
            if (h != null) return new FrameHit(i, h);
        }
        return null;
    }

    private int resync(byte[] raw, int from) {
        int limit = Math.min(raw.length - 8, from + 300);
        for (int i = from + 1; i < limit; i++) {
            if (validFramePair(raw, i) != null) return i;
        }
        return -1;
    }

    private Mp3FrameHeader validFramePair(byte[] raw, int off) {
        Mp3FrameHeader h = parseFrameHeader(raw, off);
        if (h == null) return null;
        int next = off + h.getFrameSize();
        if (next + 4 <= raw.length && parseFrameHeader(raw, next) != null) return h;
        return null;
    }

    private Mp3FrameHeader parseFrameHeader(byte[] d, int off) {
        if (off < 0 || off + 4 > d.length) return null;
        int b0 = d[off] & 0xFF, b1 = d[off + 1] & 0xFF;
        int b2 = d[off + 2] & 0xFF, b3 = d[off + 3] & 0xFF;
        if (b0 != 0xFF || (b1 & 0xE0) != 0xE0) return null;
        int versionId = (b1 >> 3) & 3;
        int layer = (b1 >> 1) & 3;
        if (layer != 1) return null;                  // 仅 Layer III
        if (versionId != 3 && versionId != 2 && versionId != 0) return null;
        int brIdx = (b2 >> 4) & 15;
        int srIdx = (b2 >> 2) & 3;
        int pad = (b2 >> 1) & 1;
        int channelMode = (b3 >> 6) & 3;
        if (brIdx < 1 || brIdx > 14 || srIdx == 3) return null;

        int bitrate;
        if (versionId == 3) {
            bitrate = BITRATES[brIdx] * 1000;
        } else {
            int[] br2 = {0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0};
            bitrate = br2[brIdx] * 1000;
        }
        int sampleRate = SAMPLERATES[srIdx];
        if (versionId == 2) sampleRate /= 2;
        else if (versionId == 0) sampleRate /= 4;
        if (bitrate == 0 || sampleRate == 0) return null;

        double mul = versionId == 3 ? 144.0 : 72.0;
        int frameSize = (int) Math.floor((bitrate * mul) / sampleRate) + pad;
        return new Mp3FrameHeader(versionId, layer, bitrate, sampleRate, frameSize, pad,
                channelMode, channelMode == 3,
                new byte[]{(byte) b0, (byte) b1, (byte) b2, (byte) b3});
    }

    private LameInfo buildLameInfo(Mp3FrameHeader h, int okFrames, int payloadBytes) {
        byte[] info = new byte[120];
        info[0] = 73; info[1] = 110; info[2] = 102; info[3] = 111; // "Info"
        info[7] = 15;
        int totalFrames = okFrames + 1;
        info[8] = (byte) ((totalFrames >> 24) & 255);
        info[9] = (byte) ((totalFrames >> 16) & 255);
        info[10] = (byte) ((totalFrames >> 8) & 255);
        info[11] = (byte) (totalFrames & 255);
        int totalBytes = h.getFrameSize() + payloadBytes;
        info[12] = (byte) ((totalBytes >> 24) & 255);
        info[13] = (byte) ((totalBytes >> 16) & 255);
        info[14] = (byte) ((totalBytes >> 8) & 255);
        info[15] = (byte) (totalBytes & 255);
        for (int i = 0; i < 100; i++) {
            int pos = (((i + 1) * 256) / 100) - 1;
            info[i + 16] = (byte) (pos & 255);
        }
        byte[] fake = new byte[h.getFrameSize()];
        fake[0] = (byte) 0xFF;
        fake[1] = (byte) 0xFB;
        fake[2] = h.getHeaderBytes()[2];
        fake[3] = (byte) 0xC0;
        // LAME/Info 扩展帧头共 141 字节（4 字节帧头 + 137 字节扩展），
        // 但低码率帧的实际帧长可能不足 141 字节，此时只写入放得下的部分。
        int infoOff = 21;
        int infoLen = Math.min(info.length, fake.length - infoOff);
        if (infoLen > 0) {
            System.arraycopy(info, 0, fake, infoOff, infoLen);
        }
        return new LameInfo(fake, totalBytes, totalFrames);
    }
}
