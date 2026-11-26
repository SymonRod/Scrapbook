package tech.serod.scrapbook.client;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import tech.serod.scrapbook.api.PngFiles;
import tech.serod.scrapbook.api.UploadQueue;

/** "Upload old screenshots": finds the PNGs in the {@code screenshots/} folder not uploaded yet. */
public final class BulkUpload {
    private BulkUpload() {
    }

    /** Blocking (reads the folder): call it in the background. */
    public static List<Path> findNew(ScrapbookServices services) throws IOException {
        Path dir = services.screenshotsDir();
        List<Path> result = new ArrayList<>();
        if (!Files.isDirectory(dir)) {
            return result;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path p : stream) {
                String name = p.getFileName().toString().toLowerCase(Locale.ROOT);
                if (!name.endsWith(".png") || !Files.isRegularFile(p)) {
                    continue;
                }
                Path abs = p.toAbsolutePath().normalize();
                if (services.registry().isUploaded(abs) || services.queue().contains(abs)) {
                    continue;
                }
                if (PngFiles.hasPngSignature(abs)) {
                    result.add(abs);
                }
            }
        }
        result.sort(Comparator.comparing(Path::toString));
        return result;
    }

    /**
     * Hands the files found to the bulk feeder, which queues them a chunk at a time.
     * Blocking (reads file dates): call it in the background. Old screenshots always start
     * private.
     */
    public static int enqueue(ScrapbookServices services, List<Path> files) {
        List<UploadQueue.Entry> entries = new ArrayList<>(files.size());
        for (Path file : files) {
            entries.add(new UploadQueue.Entry(file, takenAt(file), false, null, null, UploadQueue.Source.BULK));
        }
        if (!entries.isEmpty()) {
            services.notifier().bulkStarted(entries.size());
            services.bulkFeeder().add(entries);
        }
        return entries.size();
    }

    /** Capture time: from the file name if it is Minecraft's, otherwise the modification time. */
    static Instant takenAt(Path file) {
        return PngFiles.vanillaTimestamp(file.getFileName().toString(), ZoneId.systemDefault()).orElseGet(() -> {
            try {
                return Files.getLastModifiedTime(file).toInstant();
            } catch (IOException e) {
                return Instant.now();
            }
        });
    }
}
