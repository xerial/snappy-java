package org.xerial.snappy;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Random;

import org.junit.BeforeClass;
import org.junit.Test;

/**
 * Shuffled data is stored in files, so the pure-java implementation must produce the same bytes as the native library
 */
public class PureJavaBitShuffleTest
{
    private static final BitShuffleApi PURE = new PureJavaBitShuffle();
    private static final BitShuffleApi NATIVE = new BitShuffleNative();

    @BeforeClass
    public static void loadNativeLibrary()
    {
        // Load the library even when the tests run with org.xerial.snappy.purejava=true
        SnappyLoader.loadNativeLibrary();
    }

    private static byte[] randomBytes(int length)
    {
        byte[] bytes = new byte[length];
        new Random(length).nextBytes(bytes);
        return bytes;
    }

    private static void assertSameAsNative(int typeSize, int byteLength)
            throws Exception
    {
        String message = "type size " + typeSize + ", " + byteLength + " bytes";
        byte[] data = randomBytes(byteLength);
        int processed = byteLength - byteLength % typeSize;

        // Offsets on both sides, and extra space that must stay as it is
        byte[] input = new byte[byteLength + 3];
        System.arraycopy(data, 0, input, 3, byteLength);
        byte[] expected = new byte[byteLength + 10];
        byte[] actual = new byte[byteLength + 10];
        assertEquals(message, processed, NATIVE.shuffle(input, 3, typeSize, byteLength, expected, 5));
        assertEquals(message, processed, PURE.shuffle(input, 3, typeSize, byteLength, actual, 5));
        assertArrayEquals(message, expected, actual);

        byte[] restored = new byte[byteLength];
        assertEquals(message, processed, PURE.unshuffle(expected, 5, typeSize, byteLength, restored, 0));
        assertArrayEquals(message, Arrays.copyOf(Arrays.copyOf(data, processed), byteLength), restored);

        // Unshuffle bytes that didn't come from shuffle, too
        byte[] expectedRaw = new byte[byteLength];
        byte[] actualRaw = new byte[byteLength];
        NATIVE.unshuffle(data, 0, typeSize, byteLength, expectedRaw, 0);
        PURE.unshuffle(data, 0, typeSize, byteLength, actualRaw, 0);
        assertArrayEquals(message, expectedRaw, actualRaw);
    }

    @Test
    public void sameBytesAsNative()
            throws Exception
    {
        for (int typeSize : new int[] {1, 2, 4, 8}) {
            for (int byteLength = 0; byteLength <= 600; byteLength++) {
                assertSameAsNative(typeSize, byteLength);
            }
            // Around the end of a block, and several blocks with a shorter one at the end
            for (int byteLength = 8192 - 130; byteLength <= 8192 + 130; byteLength++) {
                assertSameAsNative(typeSize, byteLength);
            }
            for (int byteLength : new int[] {16384, 30000, 100001, 1 << 20}) {
                assertSameAsNative(typeSize, byteLength);
            }
        }
    }

    @Test
    public void primitiveArrays()
            throws Exception
    {
        int count = 5003;
        short[] shorts = new short[count];
        int[] ints = new int[count];
        long[] longs = new long[count];
        float[] floats = new float[count];
        double[] doubles = new double[count];
        Random random = new Random(3);
        for (int i = 0; i < count; i++) {
            shorts[i] = (short) random.nextInt();
            ints[i] = random.nextInt();
            longs[i] = random.nextLong();
            floats[i] = random.nextFloat();
            doubles[i] = random.nextDouble();
        }
        Object[] arrays = {shorts, ints, longs, floats, doubles};
        int[] typeSizes = {2, 4, 8, 4, 8};
        for (int i = 0; i < arrays.length; i++) {
            int byteLength = count * typeSizes[i];
            byte[] expected = new byte[byteLength];
            byte[] actual = new byte[byteLength];
            NATIVE.shuffle(arrays[i], 0, typeSizes[i], byteLength, expected, 0);
            PURE.shuffle(arrays[i], 0, typeSizes[i], byteLength, actual, 0);
            assertArrayEquals(expected, actual);

            Object restored = java.lang.reflect.Array.newInstance(arrays[i].getClass().getComponentType(), count);
            PURE.unshuffle(actual, 0, typeSizes[i], byteLength, restored, 0);
            // Compares the elements of any array type
            assertArrayEquals(new Object[] {arrays[i]}, new Object[] {restored});
        }
    }

    @Test
    public void directBuffers()
            throws Exception
    {
        byte[] data = randomBytes(20000);
        ByteBuffer input = ByteBuffer.allocateDirect(data.length + 7);
        input.position(7);
        input.put(data);
        ByteBuffer expected = ByteBuffer.allocateDirect(data.length + 9);
        ByteBuffer actual = ByteBuffer.allocateDirect(data.length + 9);
        assertEquals(data.length, NATIVE.shuffleDirectBuffer(input, 7, 4, data.length, expected, 9));
        assertEquals(data.length, PURE.shuffleDirectBuffer(input, 7, 4, data.length, actual, 9));
        assertEquals(expected, actual);

        ByteBuffer restored = ByteBuffer.allocateDirect(data.length + 7);
        assertEquals(data.length, PURE.unshuffleDirectBuffer(actual, 9, 4, data.length, restored, 7));
        input.clear();
        assertEquals(input, restored);
    }
}
