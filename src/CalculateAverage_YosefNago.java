/*
 *  Copyright 2023 The original authors
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

// run1 =  54093ms
// run2 =  51944ms
// run3 =  51553ms
// run4 =  54068ms
// run5 =  52701ms
public class CalculateAverage_YosefNago {

    static Path pathToFile = Path.of("src/measurements.txt");
    static final int NUM_OF_THREADS = Runtime.getRuntime().availableProcessors();

    // SWAR Masks
    // newline mask '\n'
    static final long NEW_LINE_MASK = 0x0a0a0a0a0a0a0a0aL;
    // semicolon mask ;
    static final long SEMICOLON_MASK = 0x3b3b3b3b3b3b3b3bL;
    // bit 7 of each byte lane - isolates the borrow signal after subtraction
    static final long HIGH_BITS = 0x8080808080808080L;
    // bit 0 of each byte lane - used to trigger borrow on zero bytes
    static final long LOW_BITS = 0x0101010101010101L;

    // Hash map configuration. Must be a power of 2 for bitwise modulo mapping.
    static final int TABLE_SIZE = 1 << 19;

    // Custom hash table layout: each entry takes 6 longs to store all station data contiguously.
    static final int ENTRY_STEPS = 6;
    static final int STATS_ARRAY_SIZE = TABLE_SIZE * ENTRY_STEPS;


    public static void main(String[] args) throws IOException, InterruptedException, ExecutionException {
        long startTime = System.currentTimeMillis();

        try (
                FileChannel fileChannel = FileChannel.open(pathToFile, StandardOpenOption.READ);
                Arena arena = Arena.ofShared();
                ExecutorService executorService = Executors.newFixedThreadPool(NUM_OF_THREADS)
        ) {
            long fileSize = fileChannel.size();

            // Map the entire file into memory
            MemorySegment ms = fileChannel
                    .map(FileChannel.MapMode.READ_ONLY, 0, fileSize, arena);

            // Calculate chunk boundaries ensuring we don't split lines across threads
            long[] chunks = splitFile(ms, fileSize);

            List<Future<long[]>> futures = new ArrayList<>();
            for (int i = 0; i < NUM_OF_THREADS; i++) {
                final long start = chunks[i];
                final long end = chunks[i + 1];
                futures.add(executorService.submit(() -> processChunk(ms, start, end)));
            }

            // Merge all thread-local tables into one sorted.
            Map<String, StationStats> results = new TreeMap<>();

            // wait futures and merge thread-local maps into the global results.
            for (Future<long[]> future : futures) {
                mergeIntoResults(future.get(), ms, results);
            }
            executorService.shutdown();

            long endTime = System.currentTimeMillis();
            printResults(results);
            System.out.println("------------------------------------");
            System.out.println("Processing time: " + (endTime - startTime) + "ms");
        } catch (RuntimeException e) {
            throw new RuntimeException(e);
        }
    }
    private static long[] splitFile(MemorySegment ms, long fileSize) {
        long[] chunks = new long[NUM_OF_THREADS + 1];
        chunks[0] = 0;
        chunks[NUM_OF_THREADS] = fileSize;
        long chunkSize = fileSize / NUM_OF_THREADS;

        for (int i = 1; i < NUM_OF_THREADS; i++) {
            long pos = Math.min(i * chunkSize, fileSize - 1);
            // scan until we hit a newline so the next thread starts cleanly
            while (pos < fileSize && ms.get(ValueLayout.JAVA_BYTE, pos) != '\n') {
                pos++;
            }
            chunks[i] = Math.min(pos + 1, fileSize);
        }
        return chunks;
    }
    private static long[] processChunk(MemorySegment ms, long start, long end) {
        // Thread-local hash table. Avoids synchronization locks entirely.
        long[] table = new long[STATS_ARRAY_SIZE];
        long pos = start;

        while (pos < end) {
            long lineStart = pos;
            long semiPos = -1;

            // SWAR Scan for ';'
            // Loading 8 bytes at once to reduce memory access operations and branch misses.
            long scanPos = pos;
            while (scanPos + 8 <= end) {
                long word = ms.get(ValueLayout.JAVA_LONG_UNALIGNED, scanPos);
                long xor = word ^ SEMICOLON_MASK;
                long matched = (xor - LOW_BITS) & (~xor) & HIGH_BITS;

                if (matched != 0) {
                    // Found the semicolon. Calculate its exact byte index within the 8-byte word.
                    int byteOffset = Long.numberOfTrailingZeros(matched) >>> 3;
                    if (ms.get(ValueLayout.JAVA_BYTE, scanPos + byteOffset) == ';') {
                        semiPos = scanPos + byteOffset;
                    }
                    // break if matched != 0.
                    break;
                }
                scanPos += 8;
            }

            // Precise Fallback
            if (semiPos == -1) {
                // If the chunk boundary is closer than 8 bytes, fall back to a standard byte-by-byte scan.
                while (scanPos < end && ms.get(ValueLayout.JAVA_BYTE, scanPos) != ';') {
                    scanPos++;
                }
                semiPos = scanPos;
            }

            if (semiPos >= end) break;

            int nameLen = (int) (semiPos - lineStart);
            long hash = hashName(ms, lineStart, nameLen);

            // Temperature Parsing
            // Custom parser. Bypassing Double.parseDouble() because the format is strictly known.
            pos = semiPos + 1;
            int temp = 0;
            boolean neg = ms.get(ValueLayout.JAVA_BYTE, pos) == '-';
            if (neg) pos++;

            while (pos < end) {
                byte b = ms.get(ValueLayout.JAVA_BYTE, pos++);
                if (b >= '0' && b <= '9') {
                    temp = temp * 10 + (b - '0');
                } else if (b == '.') {
                    // Format is always `.X`, so grab the fractional part immediately and break.
                    temp = temp * 10 + (ms.get(ValueLayout.JAVA_BYTE, pos++) - '0');
                    break;
                } else if (b == '\n' || b == '\r') {
                    break;
                }
            }
            if (neg) temp = -temp;

            // SWAR Scan for '\n'
            // Same vectorization concept applied to finding the end of the record.
            long scanNewLine = pos;
            while (scanNewLine + 8 <= end) {
                long word = ms.get(ValueLayout.JAVA_LONG_UNALIGNED, scanNewLine);
                long xor = word ^ NEW_LINE_MASK;
                long matched = (xor - LOW_BITS) & (~xor) & HIGH_BITS;

                if (matched != 0) {
                    int byteOffset = Long.numberOfTrailingZeros(matched) >>> 3;
                    pos = scanNewLine + byteOffset + 1;
                    break;
                }
                scanNewLine += 8;
            }
            // Fallback for newline
            if (pos <= scanNewLine) {
                while (pos < end && ms.get(ValueLayout.JAVA_BYTE, pos) != '\n') {
                    pos++;
                }
                pos++;
            }
            // Push parsed data directly to the thread-local hash table
            update(table, hash, ms, lineStart, nameLen, temp);
        }
        return table;
    }
    private static long hashName(MemorySegment ms, long offset, int len) {
        long h = 0;
        int i = 0;

        // Process in 8-byte blocks for hashing efficiency. FNV-1a inspired.
        for (; i + 8 <= len; i += 8) {
            h ^= ms.get(ValueLayout.JAVA_LONG_UNALIGNED, offset + i);
            h *= 0x9E3779B97F4A7C15L;
        }
        // Handle remaining tail bytes
        if (i < len) {
            long rem = 0;
            int shift = 0;
            while (i < len) {
                rem |= ((long) ms.get(ValueLayout.JAVA_BYTE, offset + i) & 0xFF) << (shift * 8);
                i++;
                shift++;
            }
            h ^= rem;
            h *= 0x9E3779B97F4A7C15L;
        }
        return h ^ (h >>> 33);
    }

    private static void update(long[] table, long hash, MemorySegment ms,
                               long offset, int len, int temp) {
        int mask = TABLE_SIZE - 1;
        int slot = (int) hash & mask;

        // Cache the first 8 bytes of the name for fast collision checks
        long first8 = len >= 8
                ? ms.get(ValueLayout.JAVA_LONG_UNALIGNED, offset)
                : readPartial(ms, offset, len);

        int step = 1;
        // Open addressing with linear probing. Highly cache-friendly.
        while (true) {
            int idx = slot * ENTRY_STEPS;
            if (table[idx + 2] == 0) {
                // Slot is empty. Initialize new station entry.
                table[idx] = packMinMax(temp, temp);
                table[idx + 1] = temp;
                table[idx + 2] = 1;      // Count
                table[idx + 3] = offset; // Store raw memory address instead of allocating a String
                table[idx + 4] = first8;
                table[idx + 5] = len;
                return;
            }

            // Collision resolution: check if its the actual same station
            if (table[idx + 4] == first8 && nameEquals(table, idx, ms, offset, len)) {
                long packed = table[idx];
                int min = unpackMin(packed);
                int max = unpackMax(packed);

                // Update aggregate stats directly in the array
                table[idx] = packMinMax(Math.min(min, temp), Math.max(max, temp));
                table[idx + 1] += temp;
                table[idx + 2]++;
                return;
            }
            slot = (slot + step) & mask;
            step++;
        }
    }
    private static boolean nameEquals(long[] table, int idx, MemorySegment ms, long offset, int len) {
        int oldLen = (int) table[idx + 5];
        if (len != oldLen) return false;

        long oldOffset = table[idx + 3];
        int i = 0;

        // Fast path: compare 8 bytes at a time
        for (; i + 8 <= len; i += 8) {
            if (ms.get(ValueLayout.JAVA_LONG_UNALIGNED, oldOffset + i) !=
                    ms.get(ValueLayout.JAVA_LONG_UNALIGNED, offset + i)) return false;
        }
        // Slow path: compare remaining tail bytes
        for (; i < len; i++) {
            if (ms.get(ValueLayout.JAVA_BYTE, oldOffset + i) !=
                    ms.get(ValueLayout.JAVA_BYTE, offset + i)) return false;
        }
        return true;
    }
    private static long readPartial(MemorySegment ms, long offset, int len) {
        long v = 0;
        for (int i = 0; i < len; i++) {
            v |= ((long) ms.get(ValueLayout.JAVA_BYTE, offset + i) & 0xFF) << (i * 8);
        }
        return v;
    }
    private static void mergeIntoResults(long[] table, MemorySegment ms,
                                         Map<String, StationStats> results) {
        // Iterate over the thread-local table and dump aggregates into the global TreeMap
        for (int i = 0; i < STATS_ARRAY_SIZE; i += ENTRY_STEPS) {
            if (table[i + 2] == 0) continue;

            long offset = table[i + 3];
            int len = (int) table[i + 5];
            // This is the ONLY place we allocate a String, and we only do it once per unique station
            byte[] bytes = new byte[len];
            MemorySegment.copy(ms, ValueLayout.JAVA_BYTE, offset, bytes, 0, len);

            String name = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);

            int min = unpackMin(table[i]);
            int max = unpackMax(table[i]);

            results.computeIfAbsent(name, k -> new StationStats())
                    .update(min, max, table[i + 1], (int) table[i + 2]);
        }
    }
    private static void printResults(Map<String, StationStats> results) {
        StringBuilder sb = new StringBuilder("{");

        boolean first = true;

        for (var e : results.entrySet()) {
            if (!first) sb.append(", ");
            first = false;

            StationStats s = e.getValue();
            // Restore float format required by challenge outputs
            double mean = Math.round((double) s.sum / s.count) / 10.0;

            sb.append(e.getKey()).append('=')
                    .append(s.min / 10.0).append('/')
                    .append(mean).append('/')
                    .append(s.max / 10.0);
        }

        sb.append('}');
        System.out.println(sb);
    }
    // Packing Min and Max into a single 64-bit long.
    // +1000 shifts the range so we don't have to deal with negative sign bits breaking bitwise shifts.
    private static long packMinMax(int min, int max) { return ((long) (min + 1000) << 32) | (max + 1000); }
    private static int unpackMin(long packed) {
        return (int) (packed >>> 32) - 1000;
    }
    private static int unpackMax(long packed) {
        return (int) packed - 1000;
    }

    static class StationStats {
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        long sum = 0;
        int count = 0;

        void update(int mi, int ma, long s, int c) {
            min = Math.min(min, mi);
            max = Math.max(max, ma);
            sum += s;
            count += c;
        }
    }

}
