package edu.cmu.cs214.walkup.receipts;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Receipt files for the kiosk printers. After a booking the service writes a
 * receipt named after the request id. The printer next to the kiosk fetches
 * it with {@code GET /api/receipts/<file>}.
 *
 * <p>The directory comes from the {@code RECEIPT_DIR} environment variable and
 * defaults to {@code receipts} under the working directory. It is created at
 * startup.
 */
public final class Receipts {

    /** Environment variable naming the receipt directory. */
    public static final String DIR_VARIABLE = "RECEIPT_DIR";

    private final String dir;

    /** Receipts kept in {@code dir}, which is created if it does not exist. */
    public Receipts(String dir) throws IOException {
        this.dir = dir;
        Files.createDirectories(Path.of(dir));
    }

    /** Receipts kept in {@code RECEIPT_DIR}, or in {@code receipts} if unset. */
    public static Receipts fromEnvironment() throws IOException {
        String configured = System.getenv(DIR_VARIABLE);
        return new Receipts(configured == null || configured.isBlank() ? "receipts" : configured);
    }

    /** Writes the receipt for one request and returns its file name. */
    public String write(String requestId, String text) throws IOException {
        String fileName = requestId + ".txt";
        Files.writeString(Paths.get(dir, fileName), text, StandardCharsets.UTF_8);
        return fileName;
    }

    /**
     * Reads the receipt file the printer asks for. Only a file directly inside
     * the receipt directory can be read: a name that leads anywhere else (with
     * {@code ..}, a subdirectory, or an absolute path) is treated as missing.
     *
     * @throws NoSuchFileException if {@code fileName} is not a file in the
     *     receipt directory
     */
    public byte[] read(String fileName) throws IOException {
        Path base = Path.of(dir).toAbsolutePath().normalize();
        Path file = base.resolve(fileName).normalize();
        if (!base.equals(file.getParent())) {
            throw new NoSuchFileException(fileName);
        }
        return Files.readAllBytes(file);
    }
}
