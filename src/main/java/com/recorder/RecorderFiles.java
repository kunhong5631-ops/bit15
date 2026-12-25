package com.recorder;

import lombok.extern.slf4j.Slf4j;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/** CSV files that are added to, so a restart or rebuild continues where the last run stopped. */
@Slf4j
final class RecorderFiles {
    private RecorderFiles() {}

    /** Appends complete lines, writing the header first when the file is new. */
    static void append(Path file, String header, List<String> lines) throws IOException {
        Files.createDirectories(file.getParent());
        StringBuilder text = new StringBuilder();
        if (!Files.exists(file) || Files.size(file) == 0) {
            text.append(header).append('\n');
        } else if (!endsWithNewline(file)) {
            text.append('\n'); // the last run was killed halfway through a line
        }
        lines.forEach(line -> text.append(line).append('\n'));
        long before = Files.exists(file) ? Files.size(file) : 0;
        try {
            try (FileChannel channel = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.APPEND)) {
                ByteBuffer bytes = StandardCharsets.UTF_8.encode(text.toString());
                while (bytes.hasRemaining()) {
                    channel.write(bytes);
                }
                channel.force(true); // a market is forgotten once its row is here, so it must survive a power cut
            }
        } catch (IOException e) {
            if (Files.exists(file) && Files.size(file) > before) { // disk full halfway: the retry writes it all again
                try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
                    channel.truncate(before);
                }
            }
            throw e;
        }
    }

    /** Lines of a .csv or .csv.gz. A damaged character becomes a replacement mark instead of an error. */
    static Stream<String> lines(Path file) throws IOException {
        InputStream in = Files.newInputStream(file);
        try {
            InputStream text = file.toString().endsWith(".gz") ? new GZIPInputStream(in) : in;
            BufferedReader reader = new BufferedReader(new InputStreamReader(text, StandardCharsets.UTF_8));
            return reader.lines().onClose(() -> {
                try {
                    reader.close();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (IOException e) {
            in.close();
            throw e;
        }
    }

    /** Adds rows by first column, replacing those already in the file. Every other row stays as it is. */
    static void upsert(Path file, String header, Map<String, String> rows) throws IOException {
        Map<String, String> added = new LinkedHashMap<>(rows);
        List<String> text = new ArrayList<>();
        if (Files.exists(file) && Files.size(file) > 0) {
            try (Stream<String> lines = lines(file)) {
                lines.forEach(line -> {
                    String key = line.split(",", 2)[0];
                    if (!rows.containsKey(key)) {
                        text.add(line);
                    } else if (added.containsKey(key)) {
                        text.add(added.remove(key));
                    }
                });
            }
        } else {
            text.add(header);
        }
        text.addAll(added.values());
        replace(file, (String.join("\n", text) + "\n").getBytes(StandardCharsets.UTF_8));
    }

    private static boolean endsWithNewline(Path file) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
            raf.seek(raf.length() - 1);
            return raf.read() == '\n';
        }
    }

    /** First column of every complete row. */
    static Set<String> firstColumn(Path file, int columns) throws IOException {
        Set<String> values = new HashSet<>();
        if (Files.exists(file)) {
            try (Stream<String> lines = lines(file)) {
                lines.skip(1).filter(l -> l.split(",", -1).length == columns)
                        .forEach(l -> values.add(l.substring(0, l.indexOf(','))));
            }
        }
        return values;
    }

    /** `file`, or file-2, file-3... if an existing one has other columns (an older version, or edited by hand). */
    static Path withHeader(Path file, String header) throws IOException {
        String name = file.getFileName().toString().replaceFirst("\\.csv$", "");
        Path candidate = file;
        for (int i = 2; Files.exists(candidate) && Files.size(candidate) > 0 && !header.equals(firstLine(candidate)); i++) {
            log.warn("Recorder — {} has different columns, leaving it alone", candidate);
            candidate = file.resolveSibling(name + "-" + i + ".csv");
        }
        return candidate;
    }

    private static String firstLine(Path file) throws IOException {
        try (Stream<String> lines = lines(file)) {
            return lines.findFirst().orElse("").replace("\uFEFF", "").strip(); // Excel adds a byte order mark
        }
    }

    /** Replaces a small file in one step, so a crash leaves either the old or the new one. */
    static void replace(Path file, byte[] content) throws IOException {
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, content);
        flushToDisk(tmp);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
    }

    /** Days before `today` that still have an uncompressed file, oldest first. */
    static List<LocalDate> daysBefore(Path folder, LocalDate today) throws IOException {
        if (!Files.isDirectory(folder)) {
            return List.of();
        }
        try (Stream<Path> list = Files.list(folder)) {
            return list.map(f -> day(f.getFileName().toString())).filter(d -> d != null && d.isBefore(today))
                    .sorted().toList();
        }
    }

    /** The day of a <date>.csv file, or null for any other file. */
    private static LocalDate day(String name) {
        try {
            return name.length() == 14 && name.endsWith(".csv") ? LocalDate.parse(name.substring(0, 10)) : null;
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** Replaces <date>.csv by <date>.csv.gz. The original goes only after the copy was read back and matches it. */
    static void compress(Path folder, LocalDate day) throws IOException {
        Path file = folder.resolve(day + ".csv");
        Path gz = folder.resolve(day + ".csv.gz");
        for (int i = 2; Files.exists(gz) && !sameContent(file, gz); i++) {
            gz = folder.resolve(day + "-" + i + ".csv.gz");
        }
        if (!Files.exists(gz)) {
            Path tmp = folder.resolve(day + ".csv.gz.tmp");
            try (OutputStream out = new SmallestGzip(Files.newOutputStream(tmp))) {
                Files.copy(file, out);
            }
            flushToDisk(tmp); // before the original goes, in case of a power cut
            if (!sameContent(file, tmp)) {
                throw new IOException("compressed copy of " + file + " does not match");
            }
            Files.move(tmp, gz, StandardCopyOption.REPLACE_EXISTING);
        }
        long before = Files.size(file);
        Files.delete(file);
        log.info("Recorder — archived {} ({} KB, was {} KB)", gz, Files.size(gz) / 1024, before / 1024);
    }

    private static void flushToDisk(Path file) throws IOException {
        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }

    /** The archives of a day, and its uncompressed file if that is still there. */
    static List<Path> filesOf(Path folder, LocalDate day) throws IOException {
        if (!Files.isDirectory(folder)) {
            return List.of();
        }
        Pattern name = Pattern.compile(day + "(-\\d+)?\\.csv\\.gz");
        List<Path> files = new ArrayList<>();
        try (Stream<Path> list = Files.list(folder)) {
            list.filter(f -> name.matcher(f.getFileName().toString()).matches())
                    .sorted(Comparator.comparingInt((Path f) -> f.getFileName().toString().length())
                            .thenComparing(f -> f)) // the first archive, then -2, -3...
                    .forEach(files::add);
        }
        Path plain = folder.resolve(day + ".csv");
        if (Files.exists(plain)) {
            files.add(plain);
        }
        return files;
    }

    private static final class SmallestGzip extends GZIPOutputStream {
        private SmallestGzip(OutputStream out) throws IOException {
            super(out, 1 << 16);
            def.setLevel(Deflater.BEST_COMPRESSION);
        }
    }

    private static boolean sameContent(Path plain, Path gz) throws IOException {
        try (InputStream a = Files.newInputStream(plain);
             InputStream compressed = Files.newInputStream(gz);
             InputStream b = new GZIPInputStream(compressed)) {
            byte[] left;
            do {
                left = a.readNBytes(1 << 16);
                if (!java.util.Arrays.equals(left, b.readNBytes(1 << 16))) {
                    return false;
                }
            } while (left.length > 0);
            return true;
        } catch (java.util.zip.ZipException | java.io.EOFException e) {
            return false; // damaged
        }
    }
}
