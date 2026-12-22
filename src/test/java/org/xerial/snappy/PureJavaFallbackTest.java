package org.xerial.snappy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Tests which implementation is chosen. Each case needs its own JVM, since the choice is made once when
 * {@link Snappy} is initialized.
 */
public class PureJavaFallbackTest
{
    private static final String WARNING = "Failed to load the native library of snappy-java";

    @Rule
    public final TemporaryFolder tempFolder = new TemporaryFolder();

    /**
     * Prints the implementation in use, after a round trip through the block, stream, and BitShuffle APIs
     */
    public static class Main
    {
        public static void main(String[] args)
                throws Exception
        {
            byte[] data = new byte[100000];
            for (int i = 0; i < data.length; i++) {
                data[i] = (byte) (i * i >>> 7);
            }
            check(data, Snappy.uncompress(Snappy.compress(data)));

            ByteArrayOutputStream block = new ByteArrayOutputStream();
            SnappyOutputStream blockOut = new SnappyOutputStream(block);
            blockOut.write(data);
            blockOut.close();
            check(data, SnappyInputStreamTest.readFully(
                    new SnappyInputStream(new ByteArrayInputStream(block.toByteArray()))));

            ByteArrayOutputStream framed = new ByteArrayOutputStream();
            SnappyFramedOutputStream framedOut = new SnappyFramedOutputStream(framed);
            framedOut.write(data);
            framedOut.close();
            check(data, SnappyInputStreamTest.readFully(
                    new SnappyFramedInputStream(new ByteArrayInputStream(framed.toByteArray()))));

            int[] numbers = {1, 1, 2, 3, 5, 8, 13, 21, 34, 55};
            if (!Arrays.equals(numbers, BitShuffle.unshuffleIntArray(BitShuffle.shuffle(numbers)))) {
                throw new AssertionError("BitShuffle round trip failed");
            }

            System.out.println("pureJava=" + Snappy.isPureJava());
        }

        private static void check(byte[] expected, byte[] actual)
        {
            if (!Arrays.equals(expected, actual)) {
                throw new AssertionError("round trip failed");
            }
        }
    }

    /**
     * Built from the loaded classes, since sbt doesn't put them in the java.class.path of the test JVM
     */
    private static String classPath()
            throws Exception
    {
        StringBuilder path = new StringBuilder();
        for (Class<?> c : new Class<?>[] {Snappy.class, Main.class, Test.class}) {
            path.append(new File(c.getProtectionDomain().getCodeSource().getLocation().toURI()).getPath());
            path.append(File.pathSeparator);
        }
        return path.toString();
    }

    private String run(String... options)
            throws Exception
    {
        List<String> command = new ArrayList<String>();
        command.add(new File(System.getProperty("java.home"), "bin/java").getPath());
        command.addAll(Arrays.asList(options));
        command.addAll(Arrays.asList("-cp", classPath(), Main.class.getName()));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        // These would override the properties under test
        builder.environment().remove("JAVA_TOOL_OPTIONS");
        builder.environment().remove("_JAVA_OPTIONS");
        Process process = builder.start();
        String output = new String(SnappyInputStreamTest.readFully(process.getInputStream()), "UTF-8");
        int exitCode = process.waitFor();
        assertEquals(output, output.contains("pureJava="), exitCode == 0);
        return output;
    }

    /**
     * Makes loading fail: there is no library to find in an empty folder
     */
    private String[] withoutNativeLibrary(String... options)
            throws Exception
    {
        List<String> all = new ArrayList<String>(Arrays.asList(options));
        all.add("-Dorg.xerial.snappy.use.systemlib=true");
        all.add("-Djava.library.path=" + tempFolder.newFolder().getPath());
        return all.toArray(new String[0]);
    }

    @Test
    public void usesNativeLibraryByDefault()
            throws Exception
    {
        String output = run();
        assertTrue(output, output.contains("pureJava=false"));
        assertFalse(output, output.contains(WARNING));
    }

    @Test
    public void fallsBackWithOneWarning()
            throws Exception
    {
        String output = run(withoutNativeLibrary());
        assertTrue(output, output.contains("pureJava=true"));
        assertEquals(output, output.indexOf(WARNING), output.lastIndexOf(WARNING));
        assertTrue(output, output.contains(WARNING));
        assertTrue(output, output.contains("UnsatisfiedLinkError"));
    }

    @Test
    public void warningTellsWhyExtractionFailed()
            throws Exception
    {
        // A regular file can't hold the extracted library
        File notFolder = tempFolder.newFile("not-a-folder");
        String output = run("-Dorg.xerial.snappy.tempdir=" + notFolder.getPath(),
                "-Djava.library.path=" + tempFolder.newFolder().getPath());
        assertTrue(output, output.contains("pureJava=true"));
        // The exception class depends on whether the file system supports POSIX permissions
        assertTrue(output, output.contains("Exception: " + notFolder.getPath()));
    }

    @Test
    public void purejavaTrueSkipsNativeLibrary()
            throws Exception
    {
        String output = run(withoutNativeLibrary("-Dorg.xerial.snappy.purejava=true"));
        // No warning shows that it didn't try to load the library
        assertEquals("pureJava=true", output.trim());
    }

    @Test
    public void readsPropertyFromConfigurationFile()
            throws Exception
    {
        File folder = tempFolder.newFolder();
        FileOutputStream out = new FileOutputStream(new File(folder, SnappyLoader.SNAPPY_SYSTEM_PROPERTIES_FILE));
        out.write("org.xerial.snappy.purejava=true".getBytes("UTF-8"));
        out.close();
        String output = run("-Xbootclasspath/a:" + folder.getPath());
        assertTrue(output, output.contains("pureJava=true"));
        assertFalse(output, output.contains(WARNING));
    }

    @Test
    public void purejavaFalseDisablesFallback()
            throws Exception
    {
        String output = run(withoutNativeLibrary("-Dorg.xerial.snappy.purejava=false"));
        assertFalse(output, output.contains("pureJava="));
        assertTrue(output, output.contains("UnsatisfiedLinkError"));

        output = run("-Dorg.xerial.snappy.purejava=false");
        assertTrue(output, output.contains("pureJava=false"));
    }
}
