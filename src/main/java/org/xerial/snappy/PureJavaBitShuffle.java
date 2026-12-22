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
 * Pure-java implementation of {@link BitShuffleApi}, used when no native library can be loaded. Its output is identical
 * to that of the native <a href="https://github.com/kiyo-masui/bitshuffle">bitshuffle</a> library.
 * <p/>
 * The elements are split into blocks. A block of n elements becomes one row of n bits for each bit of the element type:
 * bit i of the row for bit b of byte k is bit b of byte k of element i. The last n % 8 elements are copied as they are.
 */
final class PureJavaBitShuffle
        implements BitShuffleApi
{
    /**
     * Block size of the native library, which never changes, since shuffled data doesn't tell it
     */
    private static final int BLOCK_BYTES = 8192;

    @Override
    public int shuffle(Object input, int inputOffset, int typeSize, int byteLength, Object output, int outputOffset)
    {
        byte[] out = transform(PureJavaSnappy.PrimitiveArrayBytes.read(input, inputOffset, wholeElements(byteLength, typeSize)),
                typeSize, true);
        PureJavaSnappy.PrimitiveArrayBytes.write(out, out.length, output, outputOffset);
        return out.length;
    }

    @Override
    public int shuffleDirectBuffer(ByteBuffer input, int inputOffset, int typeSize, int byteLength, ByteBuffer output, int outputOffset)
    {
        byte[] out = transform(PureJavaSnappy.read(input, inputOffset, wholeElements(byteLength, typeSize)), typeSize, true);
        PureJavaSnappy.write(out, out.length, output, outputOffset);
        return out.length;
    }

    @Override
    public int unshuffle(Object input, int inputOffset, int typeSize, int byteLength, Object output, int outputOffset)
    {
        byte[] out = transform(PureJavaSnappy.PrimitiveArrayBytes.read(input, inputOffset, wholeElements(byteLength, typeSize)),
                typeSize, false);
        PureJavaSnappy.PrimitiveArrayBytes.write(out, out.length, output, outputOffset);
        return out.length;
    }

    @Override
    public int unshuffleDirectBuffer(ByteBuffer input, int inputOffset, int typeSize, int byteLength, ByteBuffer output, int outputOffset)
    {
        byte[] out = transform(PureJavaSnappy.read(input, inputOffset, wholeElements(byteLength, typeSize)), typeSize, false);
        PureJavaSnappy.write(out, out.length, output, outputOffset);
        return out.length;
    }

    private static int wholeElements(int byteLength, int typeSize)
    {
        return byteLength - byteLength % typeSize;
    }

    private static byte[] transform(byte[] in, int typeSize, boolean shuffle)
    {
        byte[] out = new byte[in.length];
        int shuffledLength = in.length - in.length % (8 * typeSize);
        // Advance by the actual length, since adding BLOCK_BYTES can overflow for inputs close to 2GB
        for (int start = 0, length; start < shuffledLength; start += length) {
            length = Math.min(BLOCK_BYTES, shuffledLength - start);
            if (shuffle) {
                shuffleBlock(in, out, start, length, typeSize);
            }
            else {
                unshuffleBlock(in, out, start, length, typeSize);
            }
        }
        System.arraycopy(in, shuffledLength, out, shuffledLength, in.length - shuffledLength);
        return out;
    }

    private static void shuffleBlock(byte[] in, byte[] out, int start, int length, int typeSize)
    {
        int rowBytes = length / typeSize / 8;
        for (int k = 0; k < typeSize; k++) {
            int rows = start + k * 8 * rowBytes;
            for (int j = 0; j < rowBytes; j++) {
                // Byte k of 8 elements in, one byte for each of 8 rows out
                scatter(transpose(gather(in, start + j * 8 * typeSize + k, typeSize)), out, rows + j, rowBytes);
            }
        }
    }

    private static void unshuffleBlock(byte[] in, byte[] out, int start, int length, int typeSize)
    {
        int rowBytes = length / typeSize / 8;
        for (int k = 0; k < typeSize; k++) {
            int rows = start + k * 8 * rowBytes;
            for (int j = 0; j < rowBytes; j++) {
                scatter(transpose(gather(in, rows + j, rowBytes)), out, start + j * 8 * typeSize + k, typeSize);
            }
        }
    }

    private static long gather(byte[] in, int position, int stride)
    {
        long x = 0;
        for (int i = 0; i < 8; i++) {
            x |= (in[position + i * stride] & 0xffL) << (8 * i);
        }
        return x;
    }

    private static void scatter(long x, byte[] out, int position, int stride)
    {
        for (int i = 0; i < 8; i++) {
            out[position + i * stride] = (byte) (x >>> (8 * i));
        }
    }

    /**
     * Transposes an 8x8 bit matrix: bit j of byte i moves to bit i of byte j
     */
    private static long transpose(long x)
    {
        long t = (x ^ (x >>> 7)) & 0x00AA00AA00AA00AAL;
        x ^= t ^ (t << 7);
        t = (x ^ (x >>> 14)) & 0x0000CCCC0000CCCCL;
        x ^= t ^ (t << 14);
        t = (x ^ (x >>> 28)) & 0x00000000F0F0F0F0L;
        return x ^ t ^ (t << 28);
    }
}
