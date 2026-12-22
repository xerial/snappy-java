/*
 * Created: Mar 14, 2013
 */
package org.xerial.snappy;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.xerial.snappy.SnappyFramed.COMPRESSED_DATA_FLAG;
import static org.xerial.snappy.SnappyFramed.HEADER_BYTES;
import static org.xerial.snappy.SnappyFramed.UNCOMPRESSED_DATA_FLAG;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.WritableByteChannel;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Map;

import org.junit.Test;
import org.xerial.snappy.pool.BufferPool;

/**
 * Tests the functionality of {@link org.xerial.snappy.SnappyFramedInputStream}
 * and {@link org.xerial.snappy.SnappyFramedOutputStream}.
 *
 * @author Brett Okken
 */
public class SnappyFramedStreamTest
{

    /**
     * @throws IOException
     */
    protected OutputStream createOutputStream(OutputStream target)
            throws IOException
    {
        return new SnappyFramedOutputStream(target);
    }

    /**
     * {@inheritDoc}
     *
     * @throws IOException
     */
    protected InputStream createInputStream(InputStream source,
            boolean verifyCheckSums)
            throws IOException
    {
        return new SnappyFramedInputStream(source, verifyCheckSums);
    }

    protected byte[] getMarkerFrame()
    {
        return HEADER_BYTES;
    }

    @Test
    public void testSimple()
            throws Exception
    {
        byte[] original = "aaaaaaaaaaaabbbbbbbaaaaaa".getBytes("utf-8");

        byte[] compressed = compress(original);
        byte[] uncompressed = uncompress(compressed);

        assertArrayEquals(uncompressed, original);
        // 10 byte stream header, 4 byte block header, 4 byte crc, 19 bytes
        assertEquals(compressed.length, 37);

        // stream header
        assertArrayEquals(Arrays.copyOf(compressed, 10), HEADER_BYTES);

        // flag: compressed
        assertEquals(toInt(compressed[10]), COMPRESSED_DATA_FLAG);

        // length: 23 = 0x000017
        assertEquals(toInt(compressed[11]), 0x17);
        assertEquals(toInt(compressed[12]), 0x00);
        assertEquals(toInt(compressed[13]), 0x00);

        // crc32c: 0x9274cda8
        assertEquals(toInt(compressed[17]), 0x92);
        assertEquals(toInt(compressed[16]), 0x74);
        assertEquals(toInt(compressed[15]), 0xCD);
        assertEquals(toInt(compressed[14]), 0xA8);
    }

    @Test
    public void testUncompressable()
            throws Exception
    {
        byte[] random = getRandom(1, 5000);
        int crc32c = maskedCrc32c(random);

        byte[] compressed = compress(random);
        byte[] uncompressed = uncompress(compressed);

        assertArrayEquals(uncompressed, random);
        assertEquals(compressed.length, random.length + 10 + 4 + 4);

        // flag: uncompressed
        assertEquals(toInt(compressed[10]), UNCOMPRESSED_DATA_FLAG);

        // length: 5004 = 0x138c
        assertEquals(toInt(compressed[13]), 0x00);
        assertEquals(toInt(compressed[12]), 0x13);
        assertEquals(toInt(compressed[11]), 0x8c);
    }

    @Test
    public void testEmptyCompression()
            throws Exception
    {
        byte[] empty = new byte[0];
        assertArrayEquals(compress(empty), HEADER_BYTES);
        assertArrayEquals(uncompress(HEADER_BYTES), empty);
    }

    @Test
    public void testEmptyCompressedFrame()
            throws Exception
    {
        // flag = 0, size = 5, crc32c of "", block data = [0] (a snappy stream of uncompressed length 0)
        byte[] emptyFrame = {0, 5, 0, 0, (byte) 0xd8, (byte) 0xea, (byte) 0x82, (byte) 0xa2, 0};
        // flag = 1, size = 5, crc32c of "a", block data = [a]
        byte[] rawFrame = {1, 5, 0, 0, (byte) 0x78, (byte) 0x6e, (byte) 0xe4, (byte) 0x28, 'a'};

        byte[] block = new byte[emptyFrame.length + rawFrame.length];
        System.arraycopy(emptyFrame, 0, block, 0, emptyFrame.length);
        System.arraycopy(rawFrame, 0, block, emptyFrame.length, rawFrame.length);

        // a frame that holds no data must not stop the reader short of the frames after it
        assertArrayEquals(uncompressBlock(block), new byte[] {'a'});

        // nor may it be reported as a readable byte of the uncompressed buffer
        InputStream in = createInputStream(new ByteArrayInputStream(
                blockToStream(emptyFrame)), true);
        try {
            assertEquals(in.read(), -1);
        }
        finally {
            in.close();
        }
    }

    @Test(expected = EOFException.class)
    public void testShortBlockHeader()
            throws Exception
    {
        uncompressBlock(new byte[] {0});
    }

    @Test(expected = EOFException.class)
    public void testShortBlockData()
            throws Exception
    {
        // flag = 0, size = 8, crc32c = 0, block data= [x, x]
        uncompressBlock(new byte[] {1, 8, 0, 0, 0, 0, 0, 0, 'x', 'x'});
    }

    @Test
    public void testUnskippableChunkFlags()
            throws Exception
    {
        for (int i = 2; i <= 0x7f; i++) {
            try {
                uncompressBlock(new byte[] {(byte) i, 5, 0, 0, 0, 0, 0, 0, 0});
                fail("no exception thrown with flag: " + Integer.toHexString(i));
            }
            catch (IOException e) {

            }
        }
    }

    @Test
    public void testSkippableChunkFlags()
            throws Exception
    {
        for (int i = 0x80; i <= 0xfe; i++) {
            try {
                uncompressBlock(new byte[] {(byte) i, 5, 0, 0, 0, 0, 0, 0, 0});
            }
            catch (IOException e) {
                fail("exception thrown with flag: " + Integer.toHexString(i));
            }
        }
    }

    @Test(expected = IOException.class)
    public void testInvalidBlockSizeZero()
            throws Exception
    {
        // flag = '0', block size = 4, crc32c = 0
        uncompressBlock(new byte[] {1, 4, 0, 0, 0, 0, 0, 0});
    }

    @Test(expected = IOException.class)
    public void testInvalidChecksum()
            throws Exception
    {
        // flag = 0, size = 5, crc32c = 0, block data = [a]
        uncompressBlock(new byte[] {1, 5, 0, 0, 0, 0, 0, 0, 'a'});
    }

    @Test
    public void testFrameWithInvalidChecksumIsNotReadable()
            throws Exception
    {
        // flag = 1, size = 8, crc32c = 0, block data = [abcd]
        byte[] block = {1, 8, 0, 0, 0, 0, 0, 0, 'a', 'b', 'c', 'd'};
        InputStream in = createInputStream(new ByteArrayInputStream(
                blockToStream(block)), true);
        try {
            in.read(new byte[4], 0, 4);
            fail("expected IOException");
        }
        catch (IOException e) {
            // expected: the frame does not match its checksum
        }
        assertEquals(-1, in.read(new byte[4], 0, 4));
        assertEquals(-1, in.read());
    }

    @Test
    public void testInvalidChecksumIgnoredWhenVerificationDisabled()
            throws Exception
    {
        // flag = 0, size = 4, crc32c = 0, block data = [a]
        byte[] block = {1, 5, 0, 0, 0, 0, 0, 0, 'a'};
        ByteArrayInputStream inputData = new ByteArrayInputStream(
                blockToStream(block));
        assertArrayEquals(toByteArray(createInputStream(inputData, false)),
                new byte[] {'a'});
    }

    @Test
    public void testTransferFrom_InputStream()
            throws IOException
    {
        final byte[] random = getRandom(0.5, 100000);

        final ByteArrayOutputStream baos = new ByteArrayOutputStream(
                random.length);
        final SnappyFramedOutputStream sfos = new SnappyFramedOutputStream(baos);

        sfos.transferFrom(new ByteArrayInputStream(random));

        sfos.close();

        final byte[] uncompressed = uncompress(baos.toByteArray());

        assertArrayEquals(random, uncompressed);
    }

    @Test
    public void testTransferFrom_ReadableByteChannel()
            throws IOException
    {
        final byte[] random = getRandom(0.5, 100000);

        final ByteArrayOutputStream baos = new ByteArrayOutputStream(
                random.length);
        final SnappyFramedOutputStream sfos = new SnappyFramedOutputStream(baos);

        sfos.transferFrom(Channels.newChannel(new ByteArrayInputStream(random)));

        sfos.close();

        final byte[] uncompressed = uncompress(baos.toByteArray());

        assertArrayEquals(random, uncompressed);
    }

    @Test
    public void testTransferTo_OutputStream()
            throws IOException
    {
        final byte[] random = getRandom(0.5, 100000);

        final byte[] compressed = compress(random);
        final SnappyFramedInputStream sfis = new SnappyFramedInputStream(
                new ByteArrayInputStream(compressed));

        final ByteArrayOutputStream baos = new ByteArrayOutputStream(
                random.length);
        sfis.transferTo(baos);

        assertArrayEquals(random, baos.toByteArray());
    }

    @Test
    public void testTransferTo_WritableByteChannel()
            throws IOException
    {
        final byte[] random = getRandom(0.5, 100000);

        final byte[] compressed = compress(random);
        final SnappyFramedInputStream sfis = new SnappyFramedInputStream(
                new ByteArrayInputStream(compressed));

        final ByteArrayOutputStream baos = new ByteArrayOutputStream(
                random.length);
        final WritableByteChannel wbc = Channels.newChannel(baos);
        sfis.transferTo(wbc);
        wbc.close();

        assertArrayEquals(random, baos.toByteArray());
    }

    @Test
    public void testTransferTo_WritableByteChannel_largerFrame()
            throws IOException
    {
        // A frame larger than the initial buffers makes the stream replace its byte[] buffer while
        // transferTo is running, so the data must still come from the current buffer
        final byte[] random = getRandom(0.5, 100000);

        final byte[] stream = new byte[HEADER_BYTES.length + 8 + random.length];
        System.arraycopy(HEADER_BYTES, 0, stream, 0, HEADER_BYTES.length);

        stream[10] = UNCOMPRESSED_DATA_FLAG;

        int length = random.length + 4;
        stream[11] = (byte) length;
        stream[12] = (byte) (length >>> 8);
        stream[13] = (byte) (length >>> 16);

        int crc32c = maskedCrc32c(random);
        stream[14] = (byte) crc32c;
        stream[15] = (byte) (crc32c >>> 8);
        stream[16] = (byte) (crc32c >>> 16);
        stream[17] = (byte) (crc32c >>> 24);

        System.arraycopy(random, 0, stream, 18, random.length);

        final SnappyFramedInputStream sfis = new SnappyFramedInputStream(
                new ByteArrayInputStream(stream));

        final ByteArrayOutputStream baos = new ByteArrayOutputStream(
                random.length);
        final WritableByteChannel wbc = Channels.newChannel(baos);
        sfis.transferTo(wbc);
        wbc.close();

        assertArrayEquals(random, baos.toByteArray());
    }

    @Test
    public void testLargerFrames_raw_()
            throws IOException
    {
        final byte[] random = getRandom(0.5, 100000);

        final byte[] stream = new byte[HEADER_BYTES.length + 8 + random.length];
        System.arraycopy(HEADER_BYTES, 0, stream, 0, HEADER_BYTES.length);

        stream[10] = UNCOMPRESSED_DATA_FLAG;

        int length = random.length + 4;
        stream[11] = (byte) length;
        stream[12] = (byte) (length >>> 8);
        stream[13] = (byte) (length >>> 16);

        int crc32c = maskedCrc32c(random);
        stream[14] = (byte) crc32c;
        stream[15] = (byte) (crc32c >>> 8);
        stream[16] = (byte) (crc32c >>> 16);
        stream[17] = (byte) (crc32c >>> 24);

        System.arraycopy(random, 0, stream, 18, random.length);

        final byte[] uncompressed = uncompress(stream);

        assertArrayEquals(random, uncompressed);
    }

    @Test
    public void testLargerFrames_compressed_()
            throws IOException
    {
        final byte[] random = getRandom(0.5, 500000);

        final byte[] compressed = Snappy.compress(random);

        final byte[] stream = new byte[HEADER_BYTES.length + 8 + compressed.length];
        System.arraycopy(HEADER_BYTES, 0, stream, 0, HEADER_BYTES.length);

        stream[10] = COMPRESSED_DATA_FLAG;

        int length = compressed.length + 4;
        stream[11] = (byte) length;
        stream[12] = (byte) (length >>> 8);
        stream[13] = (byte) (length >>> 16);

        int crc32c = maskedCrc32c(random);
        stream[14] = (byte) crc32c;
        stream[15] = (byte) (crc32c >>> 8);
        stream[16] = (byte) (crc32c >>> 16);
        stream[17] = (byte) (crc32c >>> 24);

        System.arraycopy(compressed, 0, stream, 18, compressed.length);

        final byte[] uncompressed = uncompress(stream);

        assertArrayEquals(random, uncompressed);
    }

    @Test
    public void testLargerFrames_compressed_smaller_raw_larger()
            throws IOException
    {
        final byte[] random = getRandom(0.5, 100000);

        final byte[] compressed = Snappy.compress(random);

        final byte[] stream = new byte[HEADER_BYTES.length + 8
                + compressed.length];
        System.arraycopy(HEADER_BYTES, 0, stream, 0, HEADER_BYTES.length);

        stream[10] = COMPRESSED_DATA_FLAG;

        int length = compressed.length + 4;
        stream[11] = (byte) length;
        stream[12] = (byte) (length >>> 8);
        stream[13] = (byte) (length >>> 16);

        int crc32c = maskedCrc32c(random);
        stream[14] = (byte) crc32c;
        stream[15] = (byte) (crc32c >>> 8);
        stream[16] = (byte) (crc32c >>> 16);
        stream[17] = (byte) (crc32c >>> 24);

        System.arraycopy(compressed, 0, stream, 18, compressed.length);

        final byte[] uncompressed = uncompress(stream);

        assertArrayEquals(random, uncompressed);
    }

    /**
     * Counts the allocated bytes, and checks that every buffer is released exactly once
     */
    private static class CountingBufferPool
            implements BufferPool
    {
        private final Map<Object, Boolean> inUse = new IdentityHashMap<Object, Boolean>();
        private long allocatedBytes = 0;

        @Override
        public byte[] allocateArray(int size)
        {
            allocatedBytes += size;
            byte[] array = new byte[size];
            inUse.put(array, true);
            return array;
        }

        @Override
        public void releaseArray(byte[] buffer)
        {
            assertNotNull(inUse.remove(buffer));
        }

        @Override
        public ByteBuffer allocateDirect(int size)
        {
            allocatedBytes += size;
            ByteBuffer buffer = ByteBuffer.allocateDirect(size);
            inUse.put(buffer, true);
            return buffer;
        }

        @Override
        public void releaseDirect(ByteBuffer buffer)
        {
            assertNotNull(inUse.remove(buffer));
        }
    }

    private static byte[] frame(int flag, int declaredLength, byte[] checksummed, byte[] body)
            throws IOException
    {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int crc32c = maskedCrc32c(checksummed);
        out.write(new byte[] {(byte) flag, (byte) declaredLength, (byte) (declaredLength >>> 8),
                (byte) (declaredLength >>> 16), (byte) crc32c, (byte) (crc32c >>> 8), (byte) (crc32c >>> 16),
                (byte) (crc32c >>> 24)});
        out.write(body);
        return out.toByteArray();
    }

    @Test
    public void testTruncatedLargeFrameAllocatesInProportionToInput()
            throws IOException
    {
        for (int flag : new int[] {COMPRESSED_DATA_FLAG, UNCOMPRESSED_DATA_FLAG}) {
            for (int bodyLength : new int[] {0, 100000}) {
                byte[] body = new byte[bodyLength];
                byte[] stream = blockToStream(frame(flag, 0xffffff, body, body));
                CountingBufferPool pool = new CountingBufferPool();
                SnappyFramedInputStream in = new SnappyFramedInputStream(new ByteArrayInputStream(stream), pool);
                try {
                    in.read();
                    fail("expected EOFException");
                }
                catch (EOFException e) {
                    // expected
                }
                assertTrue("allocated " + pool.allocatedBytes, pool.allocatedBytes < 1024 * 1024);
                in.close();
                assertTrue(pool.inUse.isEmpty());
            }
        }
    }

    @Test
    public void testFramesOfVariousSizesReuseGrowingBuffers()
            throws IOException
    {
        ByteArrayOutputStream blocks = new ByteArrayOutputStream();
        ByteArrayOutputStream expected = new ByteArrayOutputStream();
        // The last size is the largest an uncompressed frame can hold
        for (int size : new int[] {10, 65537, 65538, 300000, 20, 1000000, 131070, 0xffffff - 4}) {
            byte[] data = getRandom(0.5, size);
            blocks.write(frame(UNCOMPRESSED_DATA_FLAG, size + 4, data, data));
            expected.write(data);
            byte[] compressed = Snappy.compress(data);
            if (compressed.length + 4 <= 0xffffff) {
                blocks.write(frame(COMPRESSED_DATA_FLAG, compressed.length + 4, data, compressed));
                expected.write(data);
            }
        }
        // Return the input in small pieces that don't line up with the buffer sizes
        InputStream source = new ByteArrayInputStream(blockToStream(blocks.toByteArray()))
        {
            @Override
            public synchronized int read(byte[] b, int off, int len)
            {
                return super.read(b, off, Math.min(len, 4099));
            }
        };

        CountingBufferPool pool = new CountingBufferPool();
        SnappyFramedInputStream in = new SnappyFramedInputStream(source, pool);
        ByteArrayOutputStream actual = new ByteArrayOutputStream();
        in.transferTo(actual);
        in.close();

        assertArrayEquals(expected.toByteArray(), actual.toByteArray());
        assertTrue(pool.inUse.isEmpty());
    }

    private byte[] uncompressBlock(byte[] block)
            throws IOException
    {
        return uncompress(blockToStream(block));
    }

    private static byte[] blockToStream(byte[] block)
    {
        byte[] stream = new byte[HEADER_BYTES.length + block.length];
        System.arraycopy(HEADER_BYTES, 0, stream, 0, HEADER_BYTES.length);
        System.arraycopy(block, 0, stream, HEADER_BYTES.length, block.length);
        return stream;
    }

    protected byte[] compress(byte[] original)
            throws IOException
    {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        OutputStream snappyOut = createOutputStream(out);
        snappyOut.write(original);
        snappyOut.close();
        return out.toByteArray();
    }

    protected byte[] uncompress(byte[] compressed)
            throws IOException
    {
        return toByteArray(createInputStream(new ByteArrayInputStream(
                compressed), true));
    }

    private static byte[] toByteArray(InputStream createInputStream)
            throws IOException
    {
        final ByteArrayOutputStream baos = new ByteArrayOutputStream(64 * 1024);

        final byte[] buffer = new byte[8 * 1024];

        int read;
        while ((read = createInputStream.read(buffer)) > 0) {
            baos.write(buffer, 0, read);
        }

        return baos.toByteArray();
    }

    static int toInt(byte value)
    {
        return value & 0xFF;
    }

    private byte[] getRandom(double compressionRatio, int length)
    {
        RandomGenerator gen = new RandomGenerator(
                compressionRatio);
        gen.getNextPosition(length);
        byte[] random = Arrays.copyOf(gen.data, length);
        assertEquals(random.length, length);
        return random;
    }

    public static int maskedCrc32c(byte[] data)
    {
        return SnappyFramed.maskedCrc32c(new PureJavaCrc32C(), data, 0, data.length);
    }
}
