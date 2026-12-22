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
 * Pure-java implementation of {@link SnappyApi}, used when no native library can be loaded.
 * <p/>
 * It uses neither sun.misc.Unsafe nor reflection, so the methods that take raw memory addresses are not supported. Data
 * other than byte arrays is copied through a byte array.
 */
final class PureJavaSnappy
        implements SnappyApi
{
    @Override
    public long rawCompress(long inputAddr, long inputSize, long destAddr)
    {
        throw rawAddressUnsupported();
    }

    @Override
    public long rawUncompress(long inputAddr, long inputSize, long destAddr)
    {
        throw rawAddressUnsupported();
    }

    @Override
    public int rawCompress(ByteBuffer input, int inputOffset, int inputLength, ByteBuffer compressed, int outputOffset)
    {
        byte[] in = read(input, inputOffset, inputLength);
        byte[] out = new byte[maxCompressedLength(inputLength)];
        int size = PureJavaSnappyCompressor.compress(in, 0, inputLength, out, 0);
        write(out, size, compressed, outputOffset);
        return size;
    }

    @Override
    public int rawCompress(Object input, int inputOffset, int inputByteLength, Object output, int outputOffset)
    {
        byte[] in;
        int offset;
        if (input instanceof byte[]) {
            in = (byte[]) input;
            offset = inputOffset;
        }
        else {
            in = PrimitiveArrayBytes.read(input, inputOffset, inputByteLength);
            offset = 0;
        }
        if (output instanceof byte[]) {
            return PureJavaSnappyCompressor.compress(in, offset, inputByteLength, (byte[]) output, outputOffset);
        }
        byte[] out = new byte[maxCompressedLength(inputByteLength)];
        int size = PureJavaSnappyCompressor.compress(in, offset, inputByteLength, out, 0);
        PrimitiveArrayBytes.write(out, size, output, outputOffset);
        return size;
    }

    @Override
    public int rawUncompress(ByteBuffer compressed, int inputOffset, int inputLength, ByteBuffer uncompressed,
            int outputOffset)
            throws IOException
    {
        byte[] out = uncompress(read(compressed, inputOffset, inputLength), 0, inputLength);
        write(out, out.length, uncompressed, outputOffset);
        return out.length;
    }

    @Override
    public int rawUncompress(Object input, int inputOffset, int inputLength, Object output, int outputOffset)
            throws IOException
    {
        byte[] in;
        int offset;
        if (input instanceof byte[]) {
            in = (byte[]) input;
            offset = inputOffset;
        }
        else {
            in = PrimitiveArrayBytes.read(input, inputOffset, inputLength);
            offset = 0;
        }
        if (output instanceof byte[]) {
            return PureJavaSnappyDecompressor.uncompress(in, offset, inputLength, (byte[]) output, outputOffset);
        }
        byte[] out = uncompress(in, offset, inputLength);
        PrimitiveArrayBytes.write(out, out.length, output, outputOffset);
        return out.length;
    }

    /**
     * Uncompress into a new array. The callers in {@link Snappy} have already checked that the stated length is
     * plausible for the input size and fits in the output.
     */
    private static byte[] uncompress(byte[] in, int offset, int length)
            throws IOException
    {
        byte[] out = new byte[PureJavaSnappyDecompressor.uncompressedLength(in, offset, length)];
        PureJavaSnappyDecompressor.uncompress(in, offset, length, out, 0);
        return out;
    }

    @Override
    public int maxCompressedLength(int source_bytes)
    {
        return PureJavaSnappyCompressor.maxCompressedLength(source_bytes);
    }

    @Override
    public int uncompressedLength(ByteBuffer compressed, int offset, int len)
            throws IOException
    {
        // The length takes 5 bytes at most
        int headLength = Math.min(len, 5);
        return PureJavaSnappyDecompressor.uncompressedLength(read(compressed, offset, headLength), 0, headLength);
    }

    @Override
    public int uncompressedLength(Object input, int offset, int len)
            throws IOException
    {
        if (input instanceof byte[]) {
            return PureJavaSnappyDecompressor.uncompressedLength((byte[]) input, offset, len);
        }
        int headLength = Math.min(len, 5);
        return PureJavaSnappyDecompressor.uncompressedLength(
                PrimitiveArrayBytes.read(input, offset, headLength), 0, headLength);
    }

    @Override
    public long uncompressedLength(long inputAddr, long len)
    {
        throw rawAddressUnsupported();
    }

    @Override
    public boolean isValidCompressedBuffer(ByteBuffer compressed, int offset, int len)
    {
        return PureJavaSnappyDecompressor.isValid(read(compressed, offset, len), 0, len);
    }

    @Override
    public boolean isValidCompressedBuffer(Object input, int offset, int len)
    {
        if (input instanceof byte[]) {
            return PureJavaSnappyDecompressor.isValid((byte[]) input, offset, len);
        }
        return PureJavaSnappyDecompressor.isValid(PrimitiveArrayBytes.read(input, offset, len), 0, len);
    }

    @Override
    public boolean isValidCompressedBuffer(long inputAddr, long offset, long len)
    {
        throw rawAddressUnsupported();
    }

    @Override
    public void arrayCopy(Object src, int offset, int byteLength, Object dest, int dOffset)
    {
        if (src instanceof byte[] && dest instanceof byte[]) {
            System.arraycopy(src, offset, dest, dOffset, byteLength);
        }
        else {
            PrimitiveArrayBytes.write(PrimitiveArrayBytes.read(src, offset, byteLength), byteLength, dest, dOffset);
        }
    }

    private static SnappyError rawAddressUnsupported()
    {
        return new SnappyError(SnappyErrorCode.UNSUPPORTED_PLATFORM,
                "pure-java Snappy does not support raw memory addresses. Use byte arrays or ByteBuffers instead");
    }

    /**
     * Copies a range given by absolute positions, whatever the buffer's own position and limit are
     */
    private static byte[] read(ByteBuffer buffer, int offset, int length)
    {
        byte[] bytes = new byte[length];
        ByteBuffer view = buffer.duplicate();
        view.clear();
        view.position(offset);
        view.get(bytes);
        return bytes;
    }

    private static void write(byte[] bytes, int length, ByteBuffer buffer, int offset)
    {
        ByteBuffer view = buffer.duplicate();
        view.clear();
        view.position(offset);
        view.put(bytes, 0, length);
    }

    /**
     * Byte-level access to primitive arrays in the byte order of the machine, which is what the native library sees.
     * Offsets and lengths are in bytes and need not be multiples of the element size.
     */
    private static final class PrimitiveArrayBytes
    {
        static byte[] read(Object array, int offset, int length)
        {
            int size = elementSize(array);
            int first = offset / size;
            byte[] elements = readElements(array, first, elementCount(offset, length, size), size);
            int head = offset - first * size;
            if (head == 0 && elements.length == length) {
                return elements;
            }
            byte[] bytes = new byte[length];
            System.arraycopy(elements, head, bytes, 0, length);
            return bytes;
        }

        static void write(byte[] bytes, int length, Object array, int offset)
        {
            int size = elementSize(array);
            int first = offset / size;
            int count = elementCount(offset, length, size);
            // Keep the bytes of the first and last elements that are outside the range
            byte[] elements = readElements(array, first, count, size);
            System.arraycopy(bytes, 0, elements, offset - first * size, length);
            writeElements(elements, array, first, count);
        }

        /**
         * The number of elements that the byte range touches
         */
        private static int elementCount(int offset, int length, int size)
        {
            return length == 0 ? 0 : (int) (((long) offset + length - 1) / size) - offset / size + 1;
        }

        private static int elementSize(Object array)
        {
            if (array instanceof byte[] || array instanceof boolean[]) {
                return 1;
            }
            if (array instanceof short[] || array instanceof char[]) {
                return 2;
            }
            if (array instanceof int[] || array instanceof float[]) {
                return 4;
            }
            if (array instanceof long[] || array instanceof double[]) {
                return 8;
            }
            throw new IllegalArgumentException("not a primitive array: " + array.getClass().getName());
        }

        private static byte[] readElements(Object array, int first, int count, int size)
        {
            byte[] bytes = new byte[Math.multiplyExact(count, size)];
            ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder());
            if (array instanceof byte[]) {
                buffer.put((byte[]) array, first, count);
            }
            else if (array instanceof boolean[]) {
                boolean[] a = (boolean[]) array;
                for (int i = 0; i < count; i++) {
                    bytes[i] = (byte) (a[first + i] ? 1 : 0);
                }
            }
            else if (array instanceof short[]) {
                buffer.asShortBuffer().put((short[]) array, first, count);
            }
            else if (array instanceof char[]) {
                buffer.asCharBuffer().put((char[]) array, first, count);
            }
            else if (array instanceof int[]) {
                buffer.asIntBuffer().put((int[]) array, first, count);
            }
            else if (array instanceof float[]) {
                buffer.asFloatBuffer().put((float[]) array, first, count);
            }
            else if (array instanceof long[]) {
                buffer.asLongBuffer().put((long[]) array, first, count);
            }
            else {
                buffer.asDoubleBuffer().put((double[]) array, first, count);
            }
            return bytes;
        }

        private static void writeElements(byte[] bytes, Object array, int first, int count)
        {
            ByteBuffer buffer = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder());
            if (array instanceof byte[]) {
                buffer.get((byte[]) array, first, count);
            }
            else if (array instanceof boolean[]) {
                boolean[] a = (boolean[]) array;
                for (int i = 0; i < count; i++) {
                    a[first + i] = bytes[i] != 0;
                }
            }
            else if (array instanceof short[]) {
                buffer.asShortBuffer().get((short[]) array, first, count);
            }
            else if (array instanceof char[]) {
                buffer.asCharBuffer().get((char[]) array, first, count);
            }
            else if (array instanceof int[]) {
                buffer.asIntBuffer().get((int[]) array, first, count);
            }
            else if (array instanceof float[]) {
                buffer.asFloatBuffer().get((float[]) array, first, count);
            }
            else if (array instanceof long[]) {
                buffer.asLongBuffer().get((long[]) array, first, count);
            }
            else {
                buffer.asDoubleBuffer().get((double[]) array, first, count);
            }
        }
    }
}
