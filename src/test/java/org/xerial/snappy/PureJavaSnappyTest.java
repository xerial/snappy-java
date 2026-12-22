package org.xerial.snappy;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Random;

import org.junit.BeforeClass;
import org.junit.Test;

/**
 * Checks the pure-java implementation against the native library in both directions, and with streams built tag by tag
 */
public class PureJavaSnappyTest
{
    private static final byte GUARD = 0x5a;

    private static final SnappyApi PURE = new PureJavaSnappy();
    private static final SnappyApi NATIVE = new SnappyNative();

    @BeforeClass
    public static void loadNativeLibrary()
    {
        // Unlike loadSnappyApi, this loads the library even when the tests run with org.xerial.snappy.purejava=true
        SnappyLoader.loadNativeLibrary();
    }

    private static Map<String, byte[]> inputs()
            throws IOException
    {
        Map<String, byte[]> inputs = new LinkedHashMap<String, byte[]>();
        for (String file : CalgaryTest.files) {
            inputs.put(file, CalgaryTest.readFile("testdata/calgary/" + file));
        }
        Random random = new Random(11);
        byte[] noise = new byte[300000];
        random.nextBytes(noise);
        inputs.put("noise", noise);
        inputs.put("zeros", new byte[300000]);
        byte[] runs = new byte[200000];
        for (int i = 0; i < runs.length; i++) {
            runs[i] = (byte) ((i / 300) % 5);
        }
        inputs.put("runs", runs);
        // Matches at and around the farthest distance a 2-byte offset reaches
        for (int distance : new int[] {65534, 65535, 65536, 70000}) {
            byte[] far = new byte[distance * 3];
            for (int i = 0; i < far.length; i++) {
                far[i] = noise[i % distance];
            }
            inputs.put("distance " + distance, far);
        }
        for (double ratio : new double[] {0.1, 0.5, 0.9}) {
            inputs.put("ratio " + ratio, new RandomGenerator(ratio).data);
        }
        for (int length = 0; length <= 80; length++) {
            byte[] small = new byte[length];
            for (int i = 0; i < length; i++) {
                small[i] = (byte) random.nextInt(3);
            }
            inputs.put("small " + length, small);
            inputs.put("small noise " + length, Arrays.copyOf(noise, length));
            inputs.put("small zeros " + length, new byte[length]);
        }
        // Literals around the limits of the length forms
        for (int length : new int[] {255, 256, 257, 258, 65535, 65536, 65537, 65538}) {
            inputs.put("literal " + length, Arrays.copyOf(noise, length));
        }
        // Matches of each length around the limits of the copy forms
        for (int length = 4; length <= 200; length++) {
            byte[] match = Arrays.copyOf(noise, 40 + length + 30);
            for (int i = 0; i < length; i++) {
                match[40 + i] = match[i % 40];
            }
            inputs.put("match " + length, match);
        }
        inputs.put("issue 295", issue295());
        return inputs;
    }

    /**
     * The data of <a href="https://github.com/xerial/snappy-java/issues/295">#295</a>, which the former pure-java
     * implementation compressed to a stream that the native library rejected
     */
    private static byte[] issue295()
    {
        byte[] data = new byte[34873];
        Random random = new Random(87);
        int i = 0;
        for (; i < data.length - 6; i += 7) {
            for (int j = 0; j < 7; j++) {
                data[i + j] = i % 8 == 1 ? (byte) random.nextInt(256) : (byte) (j < 3 ? 1 : 2);
            }
        }
        while (i < data.length) {
            data[i++] = (byte) random.nextInt(256);
        }
        return data;
    }

    private static byte[] compress(SnappyApi api, byte[] data)
            throws IOException
    {
        byte[] out = new byte[api.maxCompressedLength(data.length)];
        return Arrays.copyOf(out, api.rawCompress((Object) data, 0, data.length, out, 0));
    }

    private static byte[] uncompress(SnappyApi api, byte[] compressed)
            throws IOException
    {
        byte[] out = new byte[api.uncompressedLength((Object) compressed, 0, compressed.length)];
        assertEquals(out.length, api.rawUncompress((Object) compressed, 0, compressed.length, out, 0));
        return out;
    }

    @Test
    public void nativeReadsPureJavaOutput()
            throws Exception
    {
        for (Map.Entry<String, byte[]> input : inputs().entrySet()) {
            byte[] compressed = compress(PURE, input.getValue());
            assertTrue(input.getKey(), NATIVE.isValidCompressedBuffer((Object) compressed, 0, compressed.length));
            assertArrayEquals(input.getKey(), input.getValue(), uncompress(NATIVE, compressed));
            assertArrayEquals(input.getKey(), input.getValue(), uncompress(PURE, compressed));
        }
    }

    @Test
    public void pureJavaReadsNativeOutput()
            throws Exception
    {
        for (Map.Entry<String, byte[]> input : inputs().entrySet()) {
            byte[] compressed = compress(NATIVE, input.getValue());
            assertTrue(input.getKey(), PURE.isValidCompressedBuffer((Object) compressed, 0, compressed.length));
            assertArrayEquals(input.getKey(), input.getValue(), uncompress(PURE, compressed));
        }
    }

    @Test
    public void compressesAboutAsSmallAsNative()
            throws Exception
    {
        long pureSize = 0;
        long nativeSize = 0;
        for (String file : CalgaryTest.files) {
            byte[] data = CalgaryTest.readFile("testdata/calgary/" + file);
            pureSize += compress(PURE, data).length;
            nativeSize += compress(NATIVE, data).length;
        }
        assertTrue(pureSize + " bytes, native: " + nativeSize, pureSize <= nativeSize * 1.1);
    }

    @Test
    public void maxCompressedLengthIsTheSame()
    {
        for (int length : new int[] {0, 1, 5, 6, 7, 1000, 65536, 1 << 30, 1840700240, 1840700300, Integer.MAX_VALUE}) {
            assertEquals(NATIVE.maxCompressedLength(length), PURE.maxCompressedLength(length));
        }
    }

    /**
     * A stream built one tag at a time, and the bytes it decodes to
     */
    private static class TagStream
    {
        final ByteArrayOutputStream tags = new ByteArrayOutputStream();
        byte[] out = new byte[1 << 17];
        int size = 0;

        TagStream literal(Random random, int length)
        {
            int n = length - 1;
            if (n < 60) {
                tags.write(n << 2);
            }
            else {
                int extraBytes = n < 1 << 8 ? 1 : n < 1 << 16 ? 2 : 3;
                tags.write((59 + extraBytes) << 2);
                for (int i = 0; i < extraBytes; i++) {
                    tags.write(n >>> (8 * i));
                }
            }
            byte[] bytes = new byte[length];
            random.nextBytes(bytes);
            tags.write(bytes, 0, length);
            System.arraycopy(bytes, 0, out, size, length);
            size += length;
            return this;
        }

        /**
         * @param offsetBytes 1 (for a length of 4 to 11 and an offset below 2048), 2, or 4
         */
        TagStream copy(int offset, int length, int offsetBytes)
        {
            if (offsetBytes == 1) {
                tags.write(((offset >>> 8) << 5) | ((length - 4) << 2) | 1);
            }
            else {
                tags.write(((length - 1) << 2) | (offsetBytes == 2 ? 2 : 3));
            }
            for (int i = 0; i < offsetBytes; i++) {
                tags.write(offset >>> (8 * i));
            }
            for (int i = 0; i < length; i++) {
                // An invalid copy only counts as output
                out[size + i] = offset > 0 && offset <= size ? out[size + i - offset] : 0;
            }
            size += length;
            return this;
        }

        byte[] bytes()
        {
            ByteArrayOutputStream stream = new ByteArrayOutputStream();
            int n = size;
            while (n >= 0x80) {
                stream.write((n & 0x7f) | 0x80);
                n >>>= 7;
            }
            stream.write(n);
            stream.write(tags.toByteArray(), 0, tags.size());
            return stream.toByteArray();
        }
    }

    /**
     * Decodes the stream from the middle of an array to the middle of another, and checks the bytes around the output
     */
    private static void assertDecodes(TagStream stream)
            throws IOException
    {
        byte[] compressed = stream.bytes();
        byte[] in = new byte[compressed.length + 50];
        Arrays.fill(in, GUARD);
        System.arraycopy(compressed, 0, in, 7, compressed.length);
        byte[] out = new byte[stream.size + 150];
        Arrays.fill(out, GUARD);
        assertTrue(PURE.isValidCompressedBuffer((Object) in, 7, compressed.length));
        assertEquals(stream.size, PURE.rawUncompress((Object) in, 7, compressed.length, out, 70));

        byte[] expected = new byte[out.length];
        Arrays.fill(expected, GUARD);
        System.arraycopy(stream.out, 0, expected, 70, stream.size);
        assertArrayEquals(expected, out);
    }

    private static void assertRejected(byte[] compressed, int size)
            throws IOException
    {
        assertFalse(PURE.isValidCompressedBuffer((Object) compressed, 0, compressed.length));
        // Bytes before the output offset would make a copy that reaches before the output look valid
        byte[] out = new byte[size + 300];
        Arrays.fill(out, GUARD);
        try {
            PURE.rawUncompress((Object) compressed, 0, compressed.length, out, 150);
            fail("a corrupt stream was accepted");
        }
        catch (SnappyIOException e) {
            assertTrue(e.getMessage(), e.getErrorCode() == SnappyErrorCode.FAILED_TO_UNCOMPRESS
                    || e.getErrorCode() == SnappyErrorCode.PARSING_ERROR);
        }
        for (int i = 0; i < 150; i++) {
            assertEquals(GUARD, out[i]);
            assertEquals(GUARD, out[150 + size + i]);
        }
    }

    @Test
    public void copiesOfEveryOffsetAndLength()
            throws Exception
    {
        Random random = new Random(7);
        for (int offsetBytes : new int[] {1, 2, 4}) {
            for (int offset = 1; offset <= 64; offset++) {
                TagStream stream = new TagStream().literal(random, 64);
                for (int length = offsetBytes == 1 ? 4 : 1; length <= (offsetBytes == 1 ? 11 : 64); length++) {
                    stream.copy(offset, length, offsetBytes);
                }
                // Copies near the end of the output, and then with more output after them for the fast loop
                assertDecodes(stream);
                assertDecodes(stream.literal(random, 200));
            }
        }
    }

    @Test
    public void literalsOfEveryLengthForm()
            throws Exception
    {
        Random random = new Random(8);
        for (int length = 1; length <= 300; length++) {
            assertDecodes(new TagStream().literal(random, length));
            assertDecodes(new TagStream().literal(random, length).copy(1, 64, 2).literal(random, 100));
        }
        for (int length : new int[] {65535, 65536, 65537, 70000}) {
            assertDecodes(new TagStream().literal(random, length).copy(length, 64, 4).literal(random, 100));
        }
    }

    private static TagStream randomTags(Random random, int count)
    {
        TagStream stream = new TagStream().literal(random, 1 + random.nextInt(40));
        for (int i = 0; i < count; i++) {
            switch (random.nextInt(8)) {
                case 0:
                case 1:
                    stream.literal(random, 1 + random.nextInt(8));
                    break;
                case 2:
                    stream.literal(random, 1 + random.nextInt(70));
                    break;
                case 3:
                    stream.copy(1 + random.nextInt(Math.min(stream.size, 16)), 1 + random.nextInt(64), 2);
                    break;
                case 4:
                    stream.copy(1 + random.nextInt(stream.size), 1 + random.nextInt(64), 4);
                    break;
                case 5:
                    stream.copy(1 + random.nextInt(Math.min(stream.size, 2047)), 4 + random.nextInt(8), 1);
                    break;
                default:
                    stream.copy(1 + random.nextInt(Math.min(stream.size, 65535)), 1 + random.nextInt(20), 2);
                    break;
            }
        }
        return stream;
    }

    @Test
    public void randomTags()
            throws Exception
    {
        Random random = new Random(9);
        for (int round = 0; round < 1000; round++) {
            assertDecodes(randomTags(random, random.nextInt(400)));
        }
    }

    @Test
    public void rejectsCopiesFromOutsideTheOutput()
            throws Exception
    {
        Random random = new Random(10);
        for (int tagsBefore = 0; tagsBefore <= 40; tagsBefore++) {
            for (int bytesAfter : new int[] {1, 200}) {
                for (int beyond : new int[] {0, 1, 8, 100}) {
                    TagStream stream = new TagStream().literal(random, 30);
                    for (int i = 0; i < tagsBefore; i++) {
                        stream.copy(8 + i % 20, 4 + i % 8, 1 + i % 2);
                    }
                    int offset = beyond == 0 ? 0 : stream.size + beyond;
                    stream.copy(offset, 4, 2).literal(random, bytesAfter);
                    assertRejected(stream.bytes(), stream.size);
                }
            }
        }
    }

    @Test
    public void rejectsTruncatedStreams()
            throws Exception
    {
        TagStream stream = randomTags(new Random(12), 60);
        byte[] compressed = stream.bytes();
        for (int length = 0; length < compressed.length; length++) {
            assertRejected(Arrays.copyOf(compressed, length), stream.size);
        }
    }

    @Test
    public void rejectsBadLengths()
            throws Exception
    {
        byte max = (byte) 0xff;
        // A literal length that overflows int
        byte[] literal = new byte[40];
        System.arraycopy(new byte[] {100, (byte) (63 << 2), max, max, max, max}, 0, literal, 0, 6);
        assertRejected(literal, 100);
        // An uncompressed length of 2GB or more, and ones that don't fit in 32 bits
        assertRejected(new byte[] {max, max, max, max, 0x0f, 0, 0}, 0);
        assertRejected(new byte[] {max, max, max, max, 0x1f, 0, 0}, 0);
        assertRejected(new byte[] {max, max, max, max, max, 0, 0}, 0);
        // More and less output than stated
        assertRejected(new byte[] {1, 1 << 2, 7, 7}, 1);
        assertRejected(new byte[] {3, 1 << 2, 7, 7}, 3);
    }

    @Test
    public void agreesWithNativeOnCorruptedStreams()
            throws Exception
    {
        Random random = new Random(13);
        int valid = 0;
        for (int round = 0; round < 50000; round++) {
            byte[] stream = randomTags(random, 1 + random.nextInt(30)).bytes();
            // Mostly keep the stated length, so that the decoders reach the tags
            int head = Math.min(2, stream.length - 1);
            for (int i = random.nextInt(3); i >= 0; i--) {
                stream[head + random.nextInt(stream.length - head)] = (byte) random.nextInt(256);
            }
            boolean expected = NATIVE.isValidCompressedBuffer((Object) stream, 0, stream.length);
            assertEquals(expected, PURE.isValidCompressedBuffer((Object) stream, 0, stream.length));
            byte[] decoded = null;
            try {
                decoded = uncompress(PURE, stream);
            }
            catch (SnappyIOException e) {
                // Compared below
            }
            assertEquals(expected, decoded != null);
            if (expected) {
                valid++;
                assertArrayEquals(uncompress(NATIVE, stream), decoded);
            }
        }
        assertTrue("both kinds of streams are tested", valid > 1000 && valid < 49000);
    }

    @Test
    public void compressStaysInsideTheGivenRanges()
            throws Exception
    {
        byte[] data = CalgaryTest.readFile("testdata/calgary/paper1");
        for (int length : new int[] {0, 1, 15, 16, 17, 100, 10000}) {
            int max = PURE.maxCompressedLength(length);
            byte[] out = new byte[max + 100];
            Arrays.fill(out, GUARD);
            int size = PURE.rawCompress((Object) data, 33, length, out, 50);
            for (int i = 0; i < 50; i++) {
                assertEquals(GUARD, out[i]);
                assertEquals(GUARD, out[50 + max + i]);
            }
            byte[] decoded = uncompress(NATIVE, Arrays.copyOfRange(out, 50, 50 + size));
            assertArrayEquals(Arrays.copyOfRange(data, 33, 33 + length), decoded);
        }
    }

    @Test
    public void primitiveArraysMatchNative()
            throws Exception
    {
        Object[] arrays = {
                new boolean[] {true, false, true, true, false, false, true, true},
                new char[] {'a', 0x3042, 'b', 0xffff},
                new short[] {1, -2, 300, Short.MIN_VALUE},
                new int[] {1, -2, 1 << 20, Integer.MIN_VALUE},
                new long[] {1, -2, 1L << 40, Long.MIN_VALUE},
                new float[] {1.5f, -0.0f, Float.NaN, Float.MAX_VALUE},
                new double[] {1.5, -0.0, Double.NaN, Double.MAX_VALUE},
        };
        int[] byteLengths = {8, 8, 8, 16, 32, 16, 32};
        for (int i = 0; i < arrays.length; i++) {
            int byteLength = byteLengths[i];
            // Ranges that start or end in the middle of an element, too
            for (int offset = 0; offset < 5; offset++) {
                int length = byteLength - offset - offset / 2;
                byte[] expected = new byte[length];
                byte[] actual = new byte[length];
                NATIVE.arrayCopy(arrays[i], offset, length, expected, 0);
                PURE.arrayCopy(arrays[i], offset, length, actual, 0);
                assertArrayEquals(expected, actual);

                byte[] compressed = new byte[PURE.maxCompressedLength(length)];
                int size = PURE.rawCompress(arrays[i], offset, length, compressed, 0);
                assertArrayEquals(expected, uncompress(NATIVE, Arrays.copyOf(compressed, size)));

                // Into an array of the same type, whose other bytes must stay as they are
                Object restored = java.lang.reflect.Array.newInstance(
                        arrays[i].getClass().getComponentType(), java.lang.reflect.Array.getLength(arrays[i]));
                assertEquals(length, PURE.rawUncompress((Object) compressed, 0, size, restored, offset));
                byte[] all = new byte[byteLength];
                NATIVE.arrayCopy(restored, 0, byteLength, all, 0);
                byte[] expectedAll = new byte[byteLength];
                System.arraycopy(expected, 0, expectedAll, offset, length);
                assertArrayEquals(expectedAll, all);
            }
        }
    }

    @Test
    public void directBuffers()
            throws Exception
    {
        byte[] data = issue295();
        ByteBuffer raw = ByteBuffer.allocateDirect(data.length + 20);
        raw.position(9);
        raw.put(data);
        ByteBuffer compressed = ByteBuffer.allocateDirect(PURE.maxCompressedLength(data.length) + 20);
        int size = PURE.rawCompress(raw, 9, data.length, compressed, 5);
        assertEquals(data.length, PURE.uncompressedLength(compressed, 5, size));
        assertTrue(PURE.isValidCompressedBuffer(compressed, 5, size));
        assertFalse(PURE.isValidCompressedBuffer(compressed, 5, size - 1));

        for (SnappyApi api : new SnappyApi[] {PURE, NATIVE}) {
            ByteBuffer restored = ByteBuffer.allocateDirect(data.length + 20);
            assertEquals(data.length, api.rawUncompress(compressed, 5, size, restored, 3));
            byte[] actual = new byte[data.length];
            restored.position(3);
            restored.get(actual);
            assertArrayEquals(data, actual);
        }
    }

    @Test
    public void rawAddressesAreUnsupported()
            throws Exception
    {
        try {
            PURE.rawCompress(0L, 0L, 0L);
            fail("raw addresses need the native library");
        }
        catch (SnappyError e) {
            assertEquals(SnappyErrorCode.UNSUPPORTED_PLATFORM, e.errorCode);
        }
    }
}
