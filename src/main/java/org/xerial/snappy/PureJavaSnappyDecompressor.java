/*--------------------------------------------------------------------------
 *  Copyright 2026 Taro L. Saito
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 *--------------------------------------------------------------------------*/
package org.xerial.snappy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Decoder of the raw Snappy format in pure Java, ported from <a href="https://github.com/wvlet/uni">Uni</a>.
 * <p/>
 * {@link #fastLoop} decodes the common tags and stops at any tag it doesn't handle or near the end of the input or
 * the output. {@link #decodeTag} then decodes one tag, checking every position, and the loop resumes. Words are read
 * and written through little-endian {@link ByteBuffer} views of the arrays, which work on Java 8 and on machines of
 * any byte order, and which the JIT compiles to plain unaligned loads and stores with bounds checks.
 */
final class PureJavaSnappyDecompressor
{
    /**
     * Input bytes the fast loop may read from a tag's first byte: two 8-byte loads after up to 6 bytes
     */
    private static final int INPUT_MARGIN = 24;

    /**
     * Output bytes two tags of the inner loop may write from the first tag's output position (16 + 24)
     */
    private static final int OUTPUT_MARGIN = 40;

    /**
     * Bit 3 of {@code Integer.rotateRight(TAG_SHIFT_MASK, tag)} is 1 for the 3-byte tags of the inner loop (2-byte
     * literals and copies with a 2-byte offset) and 0 for its 2-byte tags. It gives the tag size without waiting for
     * the load from {@link #TAGS}.
     */
    private static final int TAG_SHIFT_MASK = 0xa2a2a2a2;

    /**
     * Smallest multiple of each offset below 8 that is at least 8
     */
    private static final int[] PATTERN_DISTANCE = {0, 8, 8, 9, 8, 10, 12, 14};

    /**
     * One entry per tag byte, 0 for the tags the inner loop doesn't decode:
     * <ul>
     * <li>bits 16-31: the mask for the two bytes after the tag, which hold a copy's offset
     * <li>bits 11-15: the number of output bytes
     * <li>bits 8-10: the high offset bits of a copy with a 1-byte offset
     * <li>bit 4: set for a copy, the distance ahead of the output position of the literal store
     * <li>bit 3: set for a literal, which makes its offset 8
     * </ul>
     * An entry of 0 gives an offset of 0, which fails the offset check, so these tags need no separate test.
     */
    private static final int[] TAGS = new int[256];

    static {
        for (int tag = 0; tag < 256; tag++) {
            int x = tag >>> 2;
            int entry = 0;
            switch (tag & 3) {
                case 0:
                    if (x + 1 <= 2) {
                        entry = 8 | ((x + 1) << 11);
                    }
                    break;
                case 1:
                    entry = (0xff << 16) | ((tag >>> 5) << 8) | 16 | ((4 + (x & 7)) << 11);
                    break;
                case 2:
                    if (x + 1 <= 16) {
                        entry = (0xffff << 16) | 16 | ((x + 1) << 11);
                    }
                    break;
                default:
                    break;
            }
            TAGS[tag] = entry;
        }
    }

    private PureJavaSnappyDecompressor() {}

    /**
     * Reads the uncompressed length, an unsigned 32-bit varint at the head of the stream.
     *
     * @return the position after the varint in the high 32 bits, and the length in the low 32 bits
     */
    private static long readPreamble(byte[] src, int offset, int end)
            throws IOException
    {
        int value = 0;
        int ip = offset;
        for (int shift = 0; shift <= 28; shift += 7) {
            if (ip >= end) {
                throw new SnappyIOException(SnappyErrorCode.PARSING_ERROR, "input ends in the uncompressed length");
            }
            int b = src[ip++] & 0xff;
            if (shift == 28 && b >= 16) {
                break;
            }
            value |= (b & 0x7f) << shift;
            if (b < 0x80) {
                return state(ip, value);
            }
        }
        throw new SnappyIOException(SnappyErrorCode.PARSING_ERROR, "the uncompressed length exceeds 32 bits");
    }

    /**
     * The uncompressed length stated in the stream. A length of 2GB or more comes back as a negative value, as it does
     * from {@link SnappyNative}.
     */
    static int uncompressedLength(byte[] src, int offset, int length)
            throws IOException
    {
        return (int) readPreamble(src, offset, offset + length);
    }

    /**
     * Decodes src[offset, offset + length) into out from outOffset on. It never reads output bytes before outOffset
     * and never writes at or past outOffset + the stated uncompressed length.
     *
     * @return the number of bytes written
     */
    static int uncompress(byte[] src, int offset, int length, byte[] out, int outOffset)
            throws IOException
    {
        int end = offset + length;
        long st = readPreamble(src, offset, end);
        int ip = position(st);
        int size = (int) st;
        if (size < 0 || size > out.length - outOffset) {
            throw corrupt("the uncompressed length " + (size & 0xffffffffL) + " exceeds the output size");
        }
        int limit = outOffset + size;
        int op = outOffset;
        ByteBuffer in = littleEndian(src);
        ByteBuffer o = littleEndian(out);
        while (ip < end) {
            st = fastLoop(in, src, ip, end, o, out, outOffset, op, limit);
            ip = position(st);
            op = (int) st;
            if (ip < end) {
                st = decodeTag(src, ip, end, out, outOffset, op, limit);
                ip = position(st);
                op = (int) st;
            }
        }
        checkDecodedSize(op - outOffset, size);
        return size;
    }

    /**
     * Whether src[offset, offset + length) is a valid stream, checked without decoding its bytes
     */
    static boolean isValid(byte[] src, int offset, int length)
    {
        int end = offset + length;
        try {
            long st = readPreamble(src, offset, end);
            int ip = position(st);
            int size = (int) st;
            if (size < 0) {
                return false;
            }
            int op = 0;
            while (ip < end) {
                st = decodeTag(src, ip, end, null, 0, op, size);
                ip = position(st);
                op = (int) st;
            }
            return op == size;
        }
        catch (IOException e) {
            return false;
        }
    }

    static ByteBuffer littleEndian(byte[] array)
    {
        return ByteBuffer.wrap(array).order(ByteOrder.LITTLE_ENDIAN);
    }

    /**
     * An input and an output position as one value: ip in the high 32 bits, op in the low 32
     */
    private static long state(int ip, int op)
    {
        return ((long) ip << 32) | (op & 0xffffffffL);
    }

    private static int position(long state)
    {
        return (int) (state >>> 32);
    }

    private static IOException corrupt(String message)
    {
        return new SnappyIOException(SnappyErrorCode.FAILED_TO_UNCOMPRESS, message);
    }

    private static void checkDecodedSize(int actual, int expected)
            throws IOException
    {
        if (actual != expected) {
            throw corrupt("decoded " + actual + " bytes, but the stream states " + expected);
        }
    }

    private static int byteAt(byte[] src, int i, int end)
            throws IOException
    {
        if (i >= end) {
            throw corrupt("input ends inside a tag");
        }
        return src[i] & 0xff;
    }

    /**
     * Decodes the tag at src[start], checking every input position against end and every output position against base
     * and limit. When out is null it only checks the tag.
     *
     * @return the positions after the tag
     */
    private static long decodeTag(byte[] src, int start, int end, byte[] out, int base, int op, int limit)
            throws IOException
    {
        int tag = byteAt(src, start, end);
        int ip = start + 1;
        int kind = tag & 3;
        int len = tag >>> 2;
        if (kind == 0) {
            if (len >= 60) {
                int extraBytes = len - 59;
                len = 0;
                for (int i = 0; i < extraBytes; i++) {
                    len |= byteAt(src, ip + i, end) << (8 * i);
                }
                ip += extraBytes;
            }
            // A 4-byte length can overflow int, which makes len zero or negative
            len++;
            if (len <= 0 || len > end - ip || len > limit - op) {
                throw corrupt("a literal runs past the end of the input or the output");
            }
            if (out != null) {
                System.arraycopy(src, ip, out, op, len);
            }
            return state(ip + len, op + len);
        }

        int offset;
        if (kind == 1) {
            len = 4 + (len & 7);
            offset = ((tag >>> 5) << 8) | byteAt(src, ip, end);
            ip += 1;
        }
        else {
            len++;
            offset = byteAt(src, ip, end) | (byteAt(src, ip + 1, end) << 8);
            ip += 2;
            if (kind == 3) {
                offset |= (byteAt(src, ip, end) << 16) | (byteAt(src, ip + 1, end) << 24);
                ip += 2;
            }
        }
        if (offset <= 0 || offset > op - base) {
            throw corrupt("copy offset " + (offset & 0xffffffffL) + " is out of range");
        }
        if (len > limit - op) {
            throw corrupt("a copy runs past the end of the output");
        }
        if (out != null) {
            int from = op - offset;
            if (offset >= len) {
                System.arraycopy(out, from, out, op, len);
            }
            else {
                // The ranges overlap, which repeats a pattern
                for (int i = 0; i < len; i++) {
                    out[op + i] = out[from + i];
                }
            }
        }
        return state(ip, op + len);
    }

    /**
     * Decodes tags from src[ip] on, writing from out[op] on and never at or past out[limit]. It stops, having consumed
     * whole tags only, at a tag it doesn't decode (a corrupt one included), or near the end of the input or output.
     * <p/>
     * The next 16 input bytes sit in two registers, lo and hi. The inner loop decodes two tags of 2 or 3 input bytes
     * out of lo before it merges hi. Literals of up to 2 bytes and copies of up to 16 bytes with an offset of 8 or more
     * share one body without a branch on the tag kind, since such a branch is hard to predict:
     * <ul>
     * <li>A 16-byte move from op - offset to op. A literal has an offset of 8 in the table, so for it the move writes
     * bytes that the next step and later tags overwrite.
     * <li>An 8-byte store of the literal's bytes. For a copy it goes 16 bytes ahead, where later tags overwrite it.
     * </ul>
     *
     * @param in little-endian view of src
     * @param o little-endian view of out
     * @param base the first output position; copies must not reach before it
     * @return the positions where it stopped
     */
    private static long fastLoop(ByteBuffer in, byte[] src, int ip, int end, ByteBuffer o, byte[] out, int base, int op,
            int limit)
    {
        final int ipLimit = end - INPUT_MARGIN;
        final int opLimit = limit - OUTPUT_MARGIN;
        while (ip <= ipLimit && op <= opLimit) {
            long lo = in.getLong(ip);
            long hi = in.getLong(ip + 8);
            // The bytes of lo before hi's are merged in: enough for tag0, and ready a step earlier
            long t = lo;
            while (ip <= ipLimit && op <= opLimit) {
                int tag0 = (int) t;
                int e0 = TAGS[tag0 & 0xff];
                int off0 = ((int) (lo >>> 8) & (e0 >>> 16)) | (e0 & 0x708);
                int from0 = op - off0;
                // One test for an offset below 8, an offset before the output's start, and an entry of 0
                if (((off0 - 8) | (from0 - base)) < 0) {
                    break;
                }
                o.putLong(op, o.getLong(from0));
                o.putLong(op + 8, o.getLong(from0 + 8));
                o.putLong(op + (e0 & 16), lo >>> 8);
                op += (e0 >>> 11) & 31;
                int s0 = Integer.rotateRight(TAG_SHIFT_MASK, tag0) & 8;
                ip += 2 + (s0 >>> 3);
                long lo1 = (lo >>> 16) >>> s0;

                int tag1 = (int) lo1;
                int e1 = TAGS[tag1 & 0xff];
                int off1 = ((int) (lo1 >>> 8) & (e1 >>> 16)) | (e1 & 0x708);
                int from1 = op - off1;
                if (((off1 - 8) | (from1 - base)) < 0) {
                    break;
                }
                o.putLong(op, o.getLong(from1));
                o.putLong(op + 8, o.getLong(from1 + 8));
                o.putLong(op + (e1 & 16), lo1 >>> 8);
                op += (e1 >>> 11) & 31;
                int s1 = Integer.rotateRight(TAG_SHIFT_MASK, tag1) & 8;
                ip += 2 + (s1 >>> 3);
                t = (lo1 >>> 16) >>> s1;
                lo = t | (hi << (32 - s0 - s1));
                hi = in.getLong(ip + 8);
            }
            if (ip > ipLimit || op > opLimit) {
                break;
            }

            // The most common tags the inner loop leaves: literals of 3 to 16 bytes and copies of 17 to 32
            int tag = src[ip] & 0xff;
            int kind = tag & 3;
            int len = (tag >>> 2) + 1;
            if (kind == 0 && len <= 16) {
                o.putLong(op, in.getLong(ip + 1));
                o.putLong(op + 8, in.getLong(ip + 9));
                ip += 1 + len;
                op += len;
                continue;
            }
            if (kind == 2 && len <= 32) {
                int offset = (src[ip + 1] & 0xff) | ((src[ip + 2] & 0xff) << 8);
                if (offset >= 8 && offset <= op - base) {
                    int from = op - offset;
                    o.putLong(op, o.getLong(from));
                    o.putLong(op + 8, o.getLong(from + 8));
                    o.putLong(op + 16, o.getLong(from + 16));
                    o.putLong(op + 24, o.getLong(from + 24));
                    ip += 3;
                    op += len;
                    continue;
                }
            }
            long st = rareTag(src, ip, end, o, out, base, op, limit);
            if (st < 0) {
                break;
            }
            ip = position(st);
            op = (int) st;
        }
        return state(ip, op);
    }

    /**
     * Decodes a tag the fast loop has no path for, when it is valid and its bytes fit: a copy with a 1- or 2-byte
     * offset, or a literal of up to 60 bytes. The caller ensures ip &lt;= end - 24 and op &lt;= limit - 40.
     *
     * @return the positions after the tag, or -1 for any other tag, which {@link #decodeTag} decodes or rejects
     */
    private static long rareTag(byte[] src, int ip, int end, ByteBuffer o, byte[] out, int base, int op, int limit)
    {
        int tag = src[ip] & 0xff;
        int kind = tag & 3;
        int x = tag >>> 2;
        if (kind == 0) {
            int len = x + 1;
            if (len > 60 || len > end - ip - 1 || len > limit - op) {
                return -1;
            }
            System.arraycopy(src, ip + 1, out, op, len);
            return state(ip + 1 + len, op + len);
        }
        int len;
        int offset;
        if (kind == 1) {
            len = 4 + (x & 7);
            offset = ((tag >>> 5) << 8) | (src[ip + 1] & 0xff);
        }
        else if (kind == 2) {
            len = x + 1;
            offset = (src[ip + 1] & 0xff) | ((src[ip + 2] & 0xff) << 8);
        }
        else {
            return -1;
        }
        if (offset <= 0 || offset > op - base || len > limit - op) {
            return -1;
        }
        int from = op - offset;
        if (offset >= 8 && len <= limit - op - 8) {
            // Each 8-byte move reads bytes that are final or that an earlier move wrote
            for (int i = 0; i < len; i += 8) {
                o.putLong(op + i, o.getLong(from + i));
            }
        }
        else if (offset < 8 && len > 8 && len <= limit - op - 8) {
            // Repeat the short pattern for 8 bytes, then copy from a multiple of the offset that is at least 8
            for (int i = 0; i < 8; i++) {
                out[op + i] = out[from + i];
            }
            int distance = PATTERN_DISTANCE[offset];
            for (int i = 8; i < len; i += 8) {
                o.putLong(op + i, o.getLong(op + i - distance));
            }
        }
        else {
            for (int i = 0; i < len; i++) {
                out[op + i] = out[from + i];
            }
        }
        return state(ip + kind + 1, op + len);
    }
}
