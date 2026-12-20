package com.tuwa.pc.data;

import java.util.Arrays;

/**
 * 途蛙(Tuwa) .hd 容器 —— 加解密核心。
 *
 * 从 Android 版 (com.tuwa.server.data.HdCrypto) 逐字移植到 PC 版，算法完全一致。
 *
 * 逆向自固件 seg2（XRadio/Allwinner，段基址 0x400000）：
 *  - 密钥派生  sub_00533F20
 *  - 文本解密  crypto_dec_egdata = 0x534028
 *  - 音频解密  crypto_dec_audio  = 0x533FB8
 *  - 底层 CBC   crypto_dec_buf    = 0x533EE0
 *
 * 算法为单 DES-ECB，手工叠加 CBC 链接（IV = 8 字节 0）。
 * 本类为纯 Java 实现，不依赖任何第三方 DES 库。
 */
public final class HdCrypto {

    public static final HdCrypto INSTANCE = new HdCrypto();

    /** .hd 主头固定 40 字节。 */
    private static final int MAIN_HEADER_SIZE = 40;

    /** 文本块解密阈值：len <= 15 明文 */
    private static final int TEXT_PLAIN_MAX = 15;
    /** 文本块 16/32 字节分界 */
    private static final int TEXT_SMALL_MAX = 33;
    private static final int TEXT_SMALL_ENC = 16;
    private static final int TEXT_LARGE_ENC = 32;
    /** 音频块解密阈值：len <= 127 明文，否则前 128 字节 */
    private static final int AUDIO_PLAIN_MAX = 127;
    private static final int AUDIO_ENC_LEN = 128;

    private static final byte[] IV_ZERO = new byte[8];

    private HdCrypto() {
    }

    // ------------------------------------------------------------------
    // 密钥派生（固件 sub_00533F20 的逐指令复刻）
    // ------------------------------------------------------------------

    /**
     * 由书号推导 8 字节 DES 密钥，输出恒为可打印 ASCII（0x21..0x7E）。
     *
     * r = seed % 99
     * x = (r * seed) & 0xFFFFFFFF
     * x = (x | (x << 17)) & 0xFFFFFFFF
     * for i in 0..7:
     *     nib  = (x >> (i*4)) & 0xF
     *     v    = (nib + 0x20 + ((nib % 6) << 4)) & 0xFF
     *     if v == 0x20: v = i + 0x21
     *     key[i] = v
     *     if v == 0x7F: key[i] = 0x7E - i
     *
     * @param bookId 文件头 0x00 处的 4 字节（小端）= 书号
     * @return 8 字节密钥
     */
    public byte[] keyDerive(int bookId) {
        long x = bookId & 0xFFFFFFFFL;
        long r = x % 99L;
        x = (r * x) & 0xFFFFFFFFL;
        x = (x | ((x << 17) & 0xFFFFFFFFL)) & 0xFFFFFFFFL;

        byte[] out = new byte[8];
        for (int i = 0; i < 8; i++) {
            int nib = (int) ((x >>> (i * 4)) & 0xFL);
            int v = (nib + 0x20 + ((nib % 6) << 4)) & 0xFF;
            if (v == 0x20) {
                v = (i + 0x21) & 0xFF;
            }
            out[i] = (byte) v;
            if ((out[i] & 0xFF) == 0x7F) {
                out[i] = (byte) ((0x7E - i) & 0xFF);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 覆盖规则：只加密/解密块首部，其余保持明文
    // ------------------------------------------------------------------

    /** 文本块解密（复刻 crypto_dec_egdata）。 */
    public byte[] decryptTextBlock(byte[] block, byte[] key) {
        return decryptTextBlock(block, key, block.length);
    }

    /**
     * 文本块解密，显式指定「声明长度」。
     * declaredLen 是块的完整存储长度（含结尾 NUL）。
     */
    public byte[] decryptTextBlock(byte[] block, byte[] key, int declaredLen) {
        if (block == null) return block;
        if (key == null) return block;
        int len = declaredLen > 0 ? declaredLen : block.length;
        if (len <= TEXT_PLAIN_MAX) {
            return block;
        }
        int n = len < TEXT_SMALL_MAX ? TEXT_SMALL_ENC : TEXT_LARGE_ENC;
        if (n > block.length) {
            n = block.length - (block.length % 8);
        }
        if (n <= 0) {
            return block;
        }
        return splice(decryptCbc(key, block, 0, n), block, n);
    }

    /** 音频块解密（复刻 crypto_dec_audio）。 */
    public byte[] decryptAudioBlock(byte[] raw, byte[] key) {
        if (raw == null || key == null) return raw;
        if (raw.length <= AUDIO_PLAIN_MAX) {
            return raw;
        }
        int n = Math.min(AUDIO_ENC_LEN, raw.length - (raw.length % 8));
        return splice(decryptCbc(key, raw, 0, n), raw, n);
    }

    /** 文本块加密（生成 .hd 时使用，与 decryptTextBlock 严格互逆）。 */
    public byte[] encryptTextBlock(byte[] block, byte[] key) {
        return encryptTextBlock(block, key, block.length);
    }

    /** 文本块加密，显式指定声明长度。 */
    public byte[] encryptTextBlock(byte[] block, byte[] key, int declaredLen) {
        if (block == null || key == null) return block;
        int len = declaredLen > 0 ? declaredLen : block.length;
        if (len <= TEXT_PLAIN_MAX) {
            return block;
        }
        int n = len < TEXT_SMALL_MAX ? TEXT_SMALL_ENC : TEXT_LARGE_ENC;
        if (n > block.length) {
            n = block.length - (block.length % 8);
        }
        if (n <= 0) {
            return block;
        }
        return splice(encryptCbc(key, block, 0, n), block, n);
    }

    /** 音频块加密（生成 .hd 时使用，与 decryptAudioBlock 严格互逆）。 */
    public byte[] encryptAudioBlock(byte[] raw, byte[] key) {
        if (raw == null || key == null) return raw;
        if (raw.length <= AUDIO_PLAIN_MAX) {
            return raw;
        }
        int n = Math.min(AUDIO_ENC_LEN, raw.length - (raw.length % 8));
        return splice(encryptCbc(key, raw, 0, n), raw, n);
    }

    // ------------------------------------------------------------------
    // DES-CBC（IV = 8 × 0x00）
    // ------------------------------------------------------------------

    public byte[] encryptCbc(byte[] key, byte[] src, int off, int len) {
        if (key == null || src == null) return src;
        int n = len - (len % 8);
        byte[] out = new byte[n];
        byte[] prev = new byte[8];
        System.arraycopy(IV_ZERO, 0, prev, 0, 8);
        long[] sub = makeSubKeys(key);
        byte[] block = new byte[8];
        for (int p = 0; p < n; p += 8) {
            for (int i = 0; i < 8; i++) {
                block[i] = (byte) (src[off + p + i] ^ prev[i]);
            }
            desBlock(sub, block, false);
            System.arraycopy(block, 0, out, p, 8);
            System.arraycopy(block, 0, prev, 0, 8);
        }
        return out;
    }

    public byte[] decryptCbc(byte[] key, byte[] src, int off, int len) {
        if (key == null || src == null) return src;
        int n = len - (len % 8);
        byte[] out = new byte[n];
        byte[] prev = new byte[8];
        System.arraycopy(IV_ZERO, 0, prev, 0, 8);
        long[] sub = makeSubKeys(key);
        byte[] block = new byte[8];
        byte[] saved = new byte[8];
        for (int p = 0; p < n; p += 8) {
            System.arraycopy(src, off + p, saved, 0, 8);
            System.arraycopy(src, off + p, block, 0, 8);
            desBlock(sub, block, true);
            for (int i = 0; i < 8; i++) {
                out[p + i] = (byte) (block[i] ^ prev[i]);
            }
            System.arraycopy(saved, 0, prev, 0, 8);
        }
        return out;
    }

    /** 把 head 拼回 tail，返回新数组。 */
    private static byte[] splice(byte[] head, byte[] tail, int from) {
        byte[] out = new byte[from + Math.max(0, tail.length - from)];
        System.arraycopy(head, 0, out, 0, from);
        int rest = tail.length - from;
        if (rest > 0) {
            System.arraycopy(tail, from, out, from, rest);
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 单 DES 核心（标准 DES 表，无第三方依赖）
    // ------------------------------------------------------------------

    private static final int[] IP = {
            58, 50, 42, 34, 26, 18, 10, 2, 60, 52, 44, 36, 28, 20, 12, 4,
            62, 54, 46, 38, 30, 22, 14, 6, 64, 56, 48, 40, 32, 24, 16, 8,
            57, 49, 41, 33, 25, 17, 9, 1, 59, 51, 43, 35, 27, 19, 11, 3,
            61, 53, 45, 37, 29, 21, 13, 5, 63, 55, 47, 39, 31, 23, 15, 7};

    private static final int[] FP = {
            40, 8, 48, 16, 56, 24, 64, 32, 39, 7, 47, 15, 55, 23, 63, 31,
            38, 6, 46, 14, 54, 22, 62, 30, 37, 5, 45, 13, 53, 21, 61, 29,
            36, 4, 44, 12, 52, 20, 60, 28, 35, 3, 43, 11, 51, 19, 59, 27,
            34, 2, 42, 10, 50, 18, 58, 26, 33, 1, 41, 9, 49, 17, 57, 25};

    private static final int[] E = {
            32, 1, 2, 3, 4, 5, 4, 5, 6, 7, 8, 9, 8, 9, 10, 11, 12, 13,
            12, 13, 14, 15, 16, 17, 16, 17, 18, 19, 20, 21, 20, 21, 22, 23, 24, 25,
            24, 25, 26, 27, 28, 29, 28, 29, 30, 31, 32, 1};

    private static final int[] P = {
            16, 7, 20, 21, 29, 12, 28, 17, 1, 15, 23, 26, 5, 18, 31, 10,
            2, 8, 24, 14, 32, 27, 3, 9, 19, 13, 30, 6, 22, 11, 4, 25};

    private static final int[] PC1 = {
            57, 49, 41, 33, 25, 17, 9, 1, 58, 50, 42, 34, 26, 18,
            10, 2, 59, 51, 43, 35, 27, 19, 11, 3, 60, 52, 44, 36,
            63, 55, 47, 39, 31, 23, 15, 7, 62, 54, 46, 38, 30, 22,
            14, 6, 61, 53, 45, 37, 29, 21, 13, 5, 28, 20, 12, 4};

    private static final int[] PC2 = {
            14, 17, 11, 24, 1, 5, 3, 28, 15, 6, 21, 10,
            23, 19, 12, 4, 26, 8, 16, 7, 27, 20, 13, 2,
            41, 52, 31, 37, 47, 55, 30, 40, 51, 45, 33, 48,
            44, 49, 39, 56, 34, 53, 46, 42, 50, 36, 29, 32};

    private static final int[] SHIFTS = {1, 1, 2, 2, 2, 2, 2, 2, 1, 2, 2, 2, 2, 2, 2, 1};

    private static final int[][] SBOX = {
            {14, 4, 13, 1, 2, 15, 11, 8, 3, 10, 6, 12, 5, 9, 0, 7,
                    0, 15, 7, 4, 14, 2, 13, 1, 10, 6, 12, 11, 9, 5, 3, 8,
                    4, 1, 14, 8, 13, 6, 2, 11, 15, 12, 9, 7, 3, 10, 5, 0,
                    15, 12, 8, 2, 4, 9, 1, 7, 5, 11, 3, 14, 10, 0, 6, 13},
            {15, 1, 8, 14, 6, 11, 3, 4, 9, 7, 2, 13, 12, 0, 5, 10,
                    3, 13, 4, 7, 15, 2, 8, 14, 12, 0, 1, 10, 6, 9, 11, 5,
                    0, 14, 7, 11, 10, 4, 13, 1, 5, 8, 12, 6, 9, 3, 2, 15,
                    13, 8, 10, 1, 3, 15, 4, 2, 11, 6, 7, 12, 0, 5, 14, 9},
            {10, 0, 9, 14, 6, 3, 15, 5, 1, 13, 12, 7, 11, 4, 2, 8,
                    13, 7, 0, 9, 3, 4, 6, 10, 2, 8, 5, 14, 12, 11, 15, 1,
                    13, 6, 4, 9, 8, 15, 3, 0, 11, 1, 2, 12, 5, 10, 14, 7,
                    1, 10, 13, 0, 6, 9, 8, 7, 4, 15, 14, 3, 11, 5, 2, 12},
            {7, 13, 14, 3, 0, 6, 9, 10, 1, 2, 8, 5, 11, 12, 4, 15,
                    13, 8, 11, 5, 6, 15, 0, 3, 4, 7, 2, 12, 1, 10, 14, 9,
                    10, 6, 9, 0, 12, 11, 7, 13, 15, 1, 3, 14, 5, 2, 8, 4,
                    3, 15, 0, 6, 10, 1, 13, 8, 9, 4, 5, 11, 12, 7, 2, 14},
            {2, 12, 4, 1, 7, 10, 11, 6, 8, 5, 3, 15, 13, 0, 14, 9,
                    14, 11, 2, 12, 4, 7, 13, 1, 5, 0, 15, 10, 3, 9, 8, 6,
                    4, 2, 1, 11, 10, 13, 7, 8, 15, 9, 12, 5, 6, 3, 0, 14,
                    11, 8, 12, 7, 1, 14, 2, 13, 6, 15, 0, 9, 10, 4, 5, 3},
            {12, 1, 10, 15, 9, 2, 6, 8, 0, 13, 3, 4, 14, 7, 5, 11,
                    10, 15, 4, 2, 7, 12, 9, 5, 6, 1, 13, 14, 0, 11, 3, 8,
                    9, 14, 15, 5, 2, 8, 12, 3, 7, 0, 4, 10, 1, 13, 11, 6,
                    4, 3, 2, 12, 9, 5, 15, 10, 11, 14, 1, 7, 6, 0, 8, 13},
            {4, 11, 2, 14, 15, 0, 8, 13, 3, 12, 9, 7, 5, 10, 6, 1,
                    13, 0, 11, 7, 4, 9, 1, 10, 14, 3, 5, 12, 2, 15, 8, 6,
                    1, 4, 11, 13, 12, 3, 7, 14, 10, 15, 6, 8, 0, 5, 9, 2,
                    6, 11, 13, 8, 1, 4, 10, 7, 9, 5, 0, 15, 14, 2, 3, 12},
            {13, 2, 8, 4, 6, 15, 11, 1, 10, 9, 3, 14, 5, 0, 12, 7,
                    1, 15, 13, 8, 10, 3, 7, 4, 12, 5, 6, 11, 0, 14, 9, 2,
                    7, 11, 4, 1, 9, 12, 14, 2, 0, 6, 10, 13, 15, 3, 5, 8,
                    2, 1, 14, 7, 4, 10, 8, 13, 15, 12, 9, 0, 3, 5, 6, 11}};

    /** 由 8 字节密钥生成 16 组 48-bit 轮子密钥。 */
    private static long[] makeSubKeys(byte[] key) {
        long k = 0;
        for (int i = 0; i < 8; i++) {
            k = (k << 8) | (key[i] & 0xFFL);
        }
        long c = permute(k, PC1, 64, 56);
        int cVal = (int) (c >>> 28);
        int dVal = (int) (c & 0xFFFFFFFL);
        long[] sub = new long[16];
        for (int i = 0; i < 16; i++) {
            int s = SHIFTS[i];
            cVal = ((cVal << s) | (cVal >>> (28 - s))) & 0xFFFFFFF;
            dVal = ((dVal << s) | (dVal >>> (28 - s))) & 0xFFFFFFF;
            long cd = ((long) cVal << 28) | dVal;
            sub[i] = permute(cd, PC2, 56, 48);
        }
        return sub;
    }

    private static long permute(long input, int[] table, int inBits, int outBits) {
        long out = 0;
        for (int i = 0; i < outBits; i++) {
            out = (out << 1) | ((input >>> (inBits - table[i])) & 1L);
        }
        return out;
    }

    /** 对单个 8 字节块做 DES 加解密（decrypt=true 表示解密）。 */
    private static void desBlock(long[] sub, byte[] block, boolean decrypt) {
        long in = 0;
        for (int i = 0; i < 8; i++) {
            in = (in << 8) | (block[i] & 0xFFL);
        }
        long ip = permute(in, IP, 64, 64);
        int l = (int) (ip >>> 32);
        int r = (int) (ip & 0xFFFFFFFFL);
        for (int i = 0; i < 16; i++) {
            long subKey = sub[decrypt ? 15 - i : i];
            int next = l ^ feistel(r, subKey);
            l = r;
            r = next;
        }
        long pre = ((long) r << 32) | (l & 0xFFFFFFFFL);
        long out = permute(pre, FP, 64, 64);
        for (int i = 7; i >= 0; i--) {
            block[i] = (byte) ((out >>> ((7 - i) * 8)) & 0xFF);
        }
    }

    private static int feistel(int r, long subKey) {
        long expanded = permute(r & 0xFFFFFFFFL, E, 32, 48) ^ subKey;
        int out = 0;
        for (int i = 0; i < 8; i++) {
            int six = (int) ((expanded >>> (42 - i * 6)) & 0x3F);
            int row = ((six & 0x20) >>> 4) | (six & 1);
            int col = (six >>> 1) & 0xF;
            out = (out << 4) | SBOX[i][row * 16 + col];
        }
        return (int) permute(out & 0xFFFFFFFFL, P, 32, 32);
    }

    // ------------------------------------------------------------------
    // 文件头哈希 / CRC（生成 .hd 时使用）
    // ------------------------------------------------------------------

    /**
     * 计算头部 8 字节哈希字段（0x08/0x0C 各 4 字节）。
     *   digest = MD5( file[40 : 40 + total_size] )
     *   head[0x08] = LE_u32( digest[8..11] )
     *   head[0x0C] = LE_u32( digest[12..15] )
     */
    public long[] computeHeaderHashes(byte[] fullFile) {
        int total = 0;
        if (fullFile != null && fullFile.length >= 0x24) {
            total = (int) u32(fullFile, 0x20);
        }
        int start = MAIN_HEADER_SIZE;
        int avail = (fullFile == null ? 0 : fullFile.length) - start;
        if (avail < 0) {
            avail = 0;
        }
        if (total <= 0 || total > avail) {
            total = avail;
        }
        byte[] body = Arrays.copyOfRange(fullFile, start, start + total);
        byte[] md5 = md5(body);
        long h1 = (md5[8] & 0xFFL) | ((md5[9] & 0xFFL) << 8) | ((md5[10] & 0xFFL) << 16) | ((md5[11] & 0xFFL) << 24);
        long h2 = (md5[12] & 0xFFL) | ((md5[13] & 0xFFL) << 8) | ((md5[14] & 0xFFL) << 16) | ((md5[15] & 0xFFL) << 24);
        return new long[]{h1, h2};
    }

    /**
     * 计算主头 0x24 的 header_crc32。
     * 标准 CRC-32/ISO-HDLC（= zlib.crc32），覆盖范围 = 主头 [0x00, 0x24) 共 36 字节。
     */
    public long headerCrc32(byte[] head) {
        int len = Math.min(0x24, head == null ? 0 : head.length);
        int crc = 0xFFFFFFFF;
        for (int i = 0; i < len; i++) {
            int b = head[i] & 0xFF;
            b = reverse8(b);
            crc ^= (b << 24);
            for (int bit = 0; bit < 8; bit++) {
                crc = ((crc & 0x80000000) != 0) ? ((crc << 1) ^ 0x04C11DB7) : (crc << 1);
            }
        }
        return (reverse32(crc) ^ 0xFFFFFFFFL) & 0xFFFFFFFFL;
    }

    /** 小端读 u32；越界返回 0。 */
    public static int u32(byte[] b, int off) {
        if (b == null || off + 4 > b.length) {
            return 0;
        }
        return (b[off] & 0xFF) | ((b[off + 1] & 0xFF) << 8)
                | ((b[off + 2] & 0xFF) << 16) | ((b[off + 3] & 0xFF) << 24);
    }

    private static int reverse8(int x) {
        int r = 0;
        for (int i = 0; i < 8; i++) {
            r = (r << 1) | ((x >> i) & 1);
        }
        return r & 0xFF;
    }

    private static int reverse32(int x) {
        int r = 0;
        for (int i = 0; i < 32; i++) {
            r = (r << 1) | ((x >>> i) & 1);
        }
        return r;
    }

    // ------------------------------------------------------------------
    // 纯 Java MD5
    // ------------------------------------------------------------------

    private static final int[] MD5_K = {
            0xd76aa478, 0xe8c7b756, 0x242070db, 0xc1bdceee,
            0xf57c0faf, 0x4787c62a, 0xa8304613, 0xfd469501,
            0x698098d8, 0x8b44f7af, 0xffff5bb1, 0x895cd7be,
            0x6b901122, 0xfd987193, 0xa679438e, 0x49b40821,
            0xf61e2562, 0xc040b340, 0x265e5a51, 0xe9b6c7aa,
            0xd62f105d, 0x02441453, 0xd8a1e681, 0xe7d3fbc8,
            0x21e1cde6, 0xc33707d6, 0xf4d50d87, 0x455a14ed,
            0xa9e3e905, 0xfcefa3f8, 0x676f02d9, 0x8d2a4c8a,
            0xfffa3942, 0x8771f681, 0x6d9d6122, 0xfde5380c,
            0xa4beea44, 0x4bdecfa9, 0xf6bb4b60, 0xbebfbc70,
            0x289b7ec6, 0xeaa127fa, 0xd4ef3085, 0x04881d05,
            0xd9d4d039, 0xe6db99e5, 0x1fa27cf8, 0xc4ac5665,
            0xf4292244, 0x432aff97, 0xab9423a7, 0xfc93a039,
            0x655b59c3, 0x8f0ccc92, 0xffeff47d, 0x85845dd1,
            0x6fa87e4f, 0xfe2ce6e0, 0xa3014314, 0x4e0811a1,
            0xf7537e82, 0xbd3af235, 0x2ad7d2bb, 0xeb86d391};

    public byte[] md5(byte[] in) {
        byte[] msg = padTo64(in);
        int a0 = 0x67452301, b0 = 0xefcdab89, c0 = 0x98badcfe, d0 = 0x10325476;
        int[] s = {7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22,
                5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20,
                4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23,
                6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21};
        int[] k = MD5_K;
        byte[] blk = new byte[64];
        for (int off = 0; off < msg.length; off += 64) {
            System.arraycopy(msg, off, blk, 0, 64);
            int[] m = new int[16];
            for (int i = 0; i < 16; i++) {
                m[i] = (blk[i * 4] & 0xFF) | ((blk[i * 4 + 1] & 0xFF) << 8)
                        | ((blk[i * 4 + 2] & 0xFF) << 16) | ((blk[i * 4 + 3] & 0xFF) << 24);
            }
            int a = a0, b = b0, c = c0, d = d0;
            for (int i = 0; i < 64; i++) {
                int f, g;
                if (i < 16) {
                    f = (b & c) | (~b & d);
                    g = i;
                } else if (i < 32) {
                    f = (d & b) | (~d & c);
                    g = (5 * i + 1) % 16;
                } else if (i < 48) {
                    f = b ^ c ^ d;
                    g = (3 * i + 5) % 16;
                } else {
                    f = c ^ (b | ~d);
                    g = (7 * i) % 16;
                }
                int rotated = Integer.rotateLeft(a + f + k[i] + m[g], s[i]);
                a = d;
                d = c;
                c = b;
                b = b + rotated;
            }
            a0 += a;
            b0 += b;
            c0 += c;
            d0 += d;
        }
        byte[] out = new byte[16];
        int[] regs = {a0, b0, c0, d0};
        for (int i = 0; i < 4; i++) {
            for (int j = 0; j < 4; j++) {
                out[i * 4 + j] = (byte) ((regs[i] >>> (j * 8)) & 0xFF);
            }
        }
        return out;
    }

    private static byte[] padTo64(byte[] in) {
        long bitLen = ((long) in.length) * 8L;
        int padLen = (in.length % 64 < 56) ? (56 - in.length % 64) : (120 - in.length % 64);
        byte[] out = new byte[in.length + padLen + 8];
        System.arraycopy(in, 0, out, 0, in.length);
        out[in.length] = (byte) 0x80;
        for (int i = 0; i < 8; i++) {
            out[out.length - 8 + i] = (byte) ((bitLen >>> (i * 8)) & 0xFF);
        }
        return out;
    }
}
