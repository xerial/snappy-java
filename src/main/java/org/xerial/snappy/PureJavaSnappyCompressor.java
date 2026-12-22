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

import java.nio.ByteBuffer;

/**
 * Compressor to the raw Snappy format in pure Java, ported from <a href="https://github.com/wvlet/uni">Uni</a>.
 * <p/>
 * It follows the main loop of the reference compressor: a hash table of 4-byte sequences, a lookup stride that grows
 * while no match turns up, so that incompressible input passes quickly, and after a copy an immediate check for
 * another copy at the next position. Unlike the reference, it doesn't split the input into 64KB fragments: a candidate
 * farther back than a 2-byte offset reaches is skipped, so one table serves the whole input.
 */
final class PureJavaSnappyCompressor
{
    private static final int MIN_HASH_BITS = 8;
    private static final int MAX_HASH_BITS = 14;
    private static final int MAX_OFFSET = 65535;

    /**
     * Matches start at least this many bytes before the end, so that the word loads stay inside the input
     */
    private static final int INPUT_MARGIN = 16;

    /**
     * A literal up to this length is written as one 16-byte move when the input and the output have room for it
     */
    private static final int SHORT_LITERAL = 16;

    private PureJavaSnappyCompressor() {}

    /**
     * The largest compressed size of the given number of input bytes, as the reference defines it. The result
     * overflows to a negative value for inputs close to 2GB, as it does in {@link SnappyNative}.
     */
    static int maxCompressedLength(int length)
    {
        return (int) (32L + length + length / 6);
    }

    /**
     * Compresses src[offset, offset + length) into out from outOffset on, which must have
     * {@link #maxCompressedLength(int)} bytes of space. It may overwrite bytes of that space after the compressed data,
     * but none outside it.
     *
     * @return the compressed size
     */
    static int compress(byte[] src, int offset, int length, byte[] out, int outOffset)
    {
        ByteBuffer in = PureJavaSnappyDecompressor.littleEndian(src);
        ByteBuffer o = PureJavaSnappyDecompressor.littleEndian(out);
        int outLimit = (int) Math.min(out.length, (long) outOffset + maxCompressedLength(length));
        int op = writeVarInt(out, outOffset, length);
        return compressBlock(in, src, offset, offset + length, o, out, op, outLimit) - outOffset;
    }

    private static int writeVarInt(byte[] out, int op, int value)
    {
        while ((value & ~0x7f) != 0) {
            out[op++] = (byte) ((value & 0x7f) | 0x80);
            value >>>= 7;
        }
        out[op++] = (byte) value;
        return op;
    }

    private static int hash(int value, int shift)
    {
        return (value * 0x1e35a7bd) >>> shift;
    }

    private static int compressBlock(ByteBuffer in, byte[] src, int start, int end, ByteBuffer o, byte[] out, int op,
            int outLimit)
    {
        // Start of the pending literal bytes
        int literal = start;
        int length = end - start;
        if (length > INPUT_MARGIN) {
            // A smaller table for a short input, which would otherwise spend most of its time clearing the table
            int bits = Math.max(MIN_HASH_BITS, Math.min(MAX_HASH_BITS, 32 - Integer.numberOfLeadingZeros(length - 1)));
            int shift = 32 - bits;
            // Positions relative to start. The initial 0 is a real candidate, since every hit is compared with the input
            int[] table = new int[1 << bits];
            int limit = end - INPUT_MARGIN;
            int i = start + 1;
            search:
            while (true) {
                // Look for a match, trying fewer positions the longer none turns up
                int skip = 32;
                int next = i;
                int nextValue = in.getInt(i);
                int candidate;
                int value;
                do {
                    i = next;
                    value = nextValue;
                    next = i + (skip++ >>> 5);
                    if (next > limit) {
                        break search;
                    }
                    nextValue = in.getInt(next);
                    int h = hash(value, shift);
                    candidate = start + table[h];
                    table[h] = i - start;
                }
                while (i - candidate > MAX_OFFSET || in.getInt(candidate) != value);

                op = emitLiteral(in, src, literal, i - literal, end, o, out, op, outLimit);
                // Emit copies for as long as the position after a copy starts another one
                do {
                    int matched = 4 + matchLength(in, src, candidate + 4, i + 4, end);
                    op = emitCopy(out, op, i - candidate, matched);
                    i += matched;
                    literal = i;
                    if (i >= limit) {
                        break search;
                    }
                    // Index the last position of the copy, and look for a copy at the next one
                    table[hash(in.getInt(i - 1), shift)] = i - 1 - start;
                    value = in.getInt(i);
                    int h = hash(value, shift);
                    candidate = start + table[h];
                    table[h] = i - start;
                }
                while (i - candidate <= MAX_OFFSET && in.getInt(candidate) == value);
                i++;
            }
        }
        return emitLiteral(in, src, literal, end - literal, end, o, out, op, outLimit);
    }

    /**
     * The number of equal bytes at src[a] and src[b], counting up to end (exclusive) for b, where a is below b
     */
    private static int matchLength(ByteBuffer in, byte[] src, int a, int b, int end)
    {
        int n = 0;
        while (b + n <= end - 8) {
            long diff = in.getLong(a + n) ^ in.getLong(b + n);
            if (diff != 0) {
                // The first differing byte is the lowest non-zero one
                return n + (Long.numberOfTrailingZeros(diff) >>> 3);
            }
            n += 8;
        }
        while (b + n < end && src[a + n] == src[b + n]) {
            n++;
        }
        return n;
    }

    private static int emitLiteral(ByteBuffer in, byte[] src, int from, int length, int end, ByteBuffer o, byte[] out,
            int op, int outLimit)
    {
        if (length == 0) {
            return op;
        }
        int n = length - 1;
        if (n < 60) {
            out[op++] = (byte) (n << 2);
            if (length <= SHORT_LITERAL && from <= end - SHORT_LITERAL && op <= outLimit - SHORT_LITERAL) {
                // The next tag overwrites what lands past the literal
                o.putLong(op, in.getLong(from));
                o.putLong(op + 8, in.getLong(from + 8));
                return op + length;
            }
        }
        else {
            // 1 to 4 bytes of length after the tag
            int extraBytes = (39 - Integer.numberOfLeadingZeros(n)) >>> 3;
            out[op++] = (byte) ((59 + extraBytes) << 2);
            for (int i = 0; i < extraBytes; i++) {
                out[op++] = (byte) (n >>> (8 * i));
            }
        }
        System.arraycopy(src, from, out, op, length);
        return op + length;
    }

    private static int emitCopy(byte[] out, int op, int offset, int length)
    {
        // A copy with a 2-byte offset holds up to 64 bytes. Keep the last piece at least 4 bytes long
        while (length >= 68) {
            op = emitCopy2(out, op, offset, 64);
            length -= 64;
        }
        if (length > 64) {
            op = emitCopy2(out, op, offset, 60);
            length -= 60;
        }
        if (length <= 11 && offset < 2048) {
            out[op] = (byte) (((offset >>> 8) << 5) | ((length - 4) << 2) | 1);
            out[op + 1] = (byte) offset;
            return op + 2;
        }
        return emitCopy2(out, op, offset, length);
    }

    private static int emitCopy2(byte[] out, int op, int offset, int length)
    {
        out[op] = (byte) (((length - 1) << 2) | 2);
        out[op + 1] = (byte) offset;
        out[op + 2] = (byte) (offset >>> 8);
        return op + 3;
    }
}
