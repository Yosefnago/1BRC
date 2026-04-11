# CalculateAverage_YosefNago

A high-performance Java solution for the [One Billion Row Challenge (1BRC)](https://github.com/gunnarmorling/1brc) by Gunnar Morling.

> **Original challenge by:** [Gunnar Morling](https://github.com/gunnarmorling/1brc)  
> Licensed under the [Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0)

---

## My Runtime Results

Measured on an Intel i5-1035G1 laptop (4 cores / 8 threads), reading a 1 billion row `measurements.txt` file:

| Run | Time     |
|-----|----------|
| 1   | 54,093ms |
| 2   | 51,944ms |
| 3   | 51,553ms |
| 4   | 54,068ms |
| 5   | 52,701ms |

**Average: ~52.9 seconds**

---

## What is the 1BRC?

The One Billion Row Challenge tasks you with reading a plain-text file containing 1,000,000,000 temperature measurements and computing the min, mean, and max per weather station - as fast as possible.

Format of each line:
```
Hamburg;12.0
Bulawayo;8.9
Palembang;38.8
```

---

## Solution Overview

The solution avoids all standard Java convenience abstractions (like `BufferedReader`, `String.split()`, `Double.parseDouble()`) and replaces them with low-level, cache-friendly, and SIMD-inspired techniques:

- **Memory-mapped file I/O** - the file is mapped directly into virtual memory via `FileChannel`, skipping OS-level copies entirely.
- **SWAR (SIMD Within A Register)** - 8 bytes are loaded at a time into a `long` to scan for `;` and `\n` using bitwise arithmetic instead of per-byte comparisons.
- **Custom open-addressing hash table** - a flat `long[]` array stores all station data (no object allocation in the hot path).
- **Multi-threaded chunked processing** - the file is split into equal chunks aligned to newline boundaries, one thread per CPU core.
- **Custom integer temperature parser** - temperatures are stored as fixed-point integers (e.g. `12.3` -> `123`) to avoid floating point arithmetic on the hot path.

---

## Code Walkthrough

## Table of Contents

- [Constants and SWAR Masks](#constants-and-swar-masks)
- [Hash Table Layout](#hash-table-layout)
- [main()](#main---orchestration)
- [splitFile()](#splitfile---chunk-boundary-alignment)
- [processChunk()](#processchunk---the-hot-path)
- [hashName()](#hashname---fnv-1a-inspired-hashing)
- [update()](#update---hash-table-insert--accumulate)
- [nameEquals()](#nameequals---name-comparison)
- [readPartial()](#readpartial---tail-byte-reader)
- [packMinMax() / unpackMin() / unpackMax()](#packminmax--unpackmin--unpackmax)
- [mergeIntoResults()](#mergeinintoresults---final-aggregation)
- [printResults()](#printresults---output-formatting)

---

### Constants and SWAR Masks

```java
static final long NEW_LINE_MASK  = 0x0a0a0a0a0a0a0a0aL;
static final long SEMICOLON_MASK = 0x3b3b3b3b3b3b3b3bL;
static final long HIGH_BITS      = 0x8080808080808080L;
static final long LOW_BITS       = 0x0101010101010101L;
```

These masks are the foundation of SWAR (SIMD Within A Register) processing.
Instead of reading one byte at a time to find `;` or `\n`, we load 8 bytes into a single `long`
and use bitwise tricks to detect the target byte across all 8 positions simultaneously.

- `NEW_LINE_MASK` / `SEMICOLON_MASK` - the ASCII value of the target character repeated 8 times across a 64-bit long.
- `HIGH_BITS` - used to isolate the borrow signal (bit 7 of each byte) after a subtraction.
- `LOW_BITS` - used to trigger a borrow carry in zero-detection arithmetic.

The zero-byte detection formula is:
```
long matched = (xor - LOW_BITS) & (~xor) & HIGH_BITS;
```
If `matched != 0`, at least one of the 8 bytes equals the target character.

---

### Hash Table Layout

```java
static final int TABLE_SIZE       = 1 << 19;   // 524,288 slots
static final int ENTRY_STEPS      = 6;          // 6 longs per entry
static final int STATS_ARRAY_SIZE = TABLE_SIZE * ENTRY_STEPS;
```

Instead of a `HashMap<String, StationStats>`, the solution uses a flat `long[]` array as a hash table.
Each slot occupies exactly 6 consecutive longs:

| Index     | What is stored                                          |
|-----------|---------------------------------------------------------|
| `idx + 0` | Packed min and max (both in a single long)              |
| `idx + 1` | Running temperature sum                                 |
| `idx + 2` | Record count (0 = empty slot)                           |
| `idx + 3` | Byte offset of the station name in the memory-mapped file |
| `idx + 4` | First 8 bytes of the station name (fast collision check)|
| `idx + 5` | Station name length                                     |

This layout avoids object allocation entirely in the hot path - no `String`, no wrapper objects,
no GC pressure. Every field is a primitive `long`.

---

### `main()` - Orchestration

```java
FileChannel fileChannel = FileChannel.open(pathToFile, StandardOpenOption.READ);
Arena arena = Arena.ofShared();
MemorySegment ms = fileChannel.map(FileChannel.MapMode.READ_ONLY, 0, fileSize, arena);
```

The entire file is memory-mapped into a `MemorySegment`. This means the OS maps the file's
pages directly into the process's virtual address space - no heap allocation, no copy.
Reads happen on demand when the CPU touches each page.

```java
long[] chunks = splitFile(ms, fileSize);
List<Future<long[]>> futures = new ArrayList<>();
for (int i = 0; i < NUM_OF_THREADS; i++) {
    futures.add(executorService.submit(() -> processChunk(ms, start, end)));
}
```

The file is divided into `N` chunks (one per CPU core). Each thread gets its own start/end byte
offset and processes independently - no locking, no shared state.

---

### `splitFile()` - Chunk Boundary Alignment

```java
long pos = Math.min(i * chunkSize, fileSize - 1);
while (pos < fileSize && ms.get(ValueLayout.JAVA_BYTE, pos) != '\n') {
    pos++;
}
chunks[i] = Math.min(pos + 1, fileSize);
```

Raw byte division would split a line across two threads. To prevent this, after calculating
each estimated boundary, we scan forward until we hit a newline character.
This guarantees every thread starts at the beginning of a clean line.

---

### `processChunk()` - The Hot Path

This is where almost all CPU time is spent. For each line in the chunk:

**1. SWAR scan for `;`**

```java
long word = ms.get(ValueLayout.JAVA_LONG_UNALIGNED, scanPos);
long xor = word ^ SEMICOLON_MASK;
long matched = (xor - LOW_BITS) & (~xor) & HIGH_BITS;

if (matched != 0) {
    int byteOffset = Long.numberOfTrailingZeros(matched) >>> 3;
    semiPos = scanPos + byteOffset;
    break;
}
scanPos += 8;
```

We XOR the 8-byte word with the semicolon mask. If any byte was `;`, that byte becomes `0x00`
after the XOR. The zero-byte detection formula then fires, and `numberOfTrailingZeros` tells
us exactly which byte position matched (dividing by 8 converts bit offset to byte offset).

**2. Custom temperature parser**

```java
boolean neg = ms.get(ValueLayout.JAVA_BYTE, pos) == '-';
if (neg) pos++;

while (pos < end) {
    byte b = ms.get(ValueLayout.JAVA_BYTE, pos++);
    if (b >= '0' && b <= '9') {
        temp = temp * 10 + (b - '0');
    } else if (b == '.') {
        temp = temp * 10 + (ms.get(ValueLayout.JAVA_BYTE, pos++) - '0');
        break;
    }
}
if (neg) temp = -temp;
```

`Double.parseDouble()` is expensive and far too general for this known format.
Since temperatures are always in the form `-?XX.X` or `-?X.X`, we parse directly into an integer
(e.g. `12.3` -> `123`). This avoids all floating-point arithmetic until the final output step.

**3. SWAR scan for `\n`**

The same zero-byte detection trick is applied again to quickly skip to the next line after
reading the temperature.

---

### `hashName()` - FNV-1a Inspired Hashing

```java
for (; i + 8 <= len; i += 8) {
    h ^= ms.get(ValueLayout.JAVA_LONG_UNALIGNED, offset + i);
    h *= 0x9E3779B97F4A7C15L;
}
```

Instead of hashing one byte at a time, we process 8 bytes per iteration using unaligned long reads.
The multiplier `0x9E3779B97F4A7C15L` is the 64-bit Fibonacci hashing constant - it spreads bits
well and is extremely fast. Remaining tail bytes are packed into a single `long` and processed
in one final step. This computes a clean, low-collision hash without any heap allocation.

---

### `update()` - Hash Table Insert / Accumulate

```java
int slot = (int) hash & mask;
```

`TABLE_SIZE` is a power of 2, so `& mask` replaces a modulo operation with a single bitwise AND.

```java
if (table[idx + 2] == 0) {
    // Empty slot: initialize new station
    table[idx]     = packMinMax(temp, temp);
    table[idx + 1] = temp;
    table[idx + 2] = 1;
    table[idx + 3] = offset;
    table[idx + 4] = first8;
    table[idx + 5] = len;
    return;
}
```

On an empty slot, we store all station metadata directly into the flat array.
The station name is not copied - we only store its byte offset in the memory-mapped file.

```java
if (table[idx + 4] == first8 && nameEquals(table, idx, ms, offset, len)) {
    // Same station: update aggregates
    table[idx]     = packMinMax(Math.min(min, temp), Math.max(max, temp));
    table[idx + 1] += temp;
    table[idx + 2]++;
    return;
}
slot = (slot + step) & mask;
step++;
```

Collision resolution uses open addressing with linear probing.
The fast path compares the first 8 bytes of the name (`first8`) before calling full name comparison,
eliminating expensive byte-by-byte checks for most mismatches.

---

### `nameEquals()` - Name Comparison

```java
for (; i + 8 <= len; i += 8) {
    if (ms.get(ValueLayout.JAVA_LONG_UNALIGNED, oldOffset + i) !=
            ms.get(ValueLayout.JAVA_LONG_UNALIGNED, offset + i)) return false;
}
for (; i < len; i++) {
    if (ms.get(ValueLayout.JAVA_BYTE, oldOffset + i) !=
            ms.get(ValueLayout.JAVA_BYTE, offset + i)) return false;
}
return true;
```

Compares two station names 8 bytes at a time using unaligned long reads. Only the remaining
tail bytes fall back to a byte-by-byte loop. Called by `update()` after the fast `first8` pre-check.

---

### `readPartial()` - Tail Byte Reader

```java
private static long readPartial(MemorySegment ms, long offset, int len) {
    long v = 0;
    for (int i = 0; i < len; i++) {
        v |= ((long) ms.get(ValueLayout.JAVA_BYTE, offset + i) & 0xFF) << (i * 8);
    }
    return v;
}
```

Used by `update()` when a station name is shorter than 8 bytes and cannot fill a full long.
Packs the remaining bytes into a single `long` for the `first8` fast-comparison field.

---

### `packMinMax()` / `unpackMin()` / `unpackMax()`

```java
private static long packMinMax(int min, int max) {
    return ((long) (min + 1000) << 32) | (max + 1000);
}
private static int unpackMin(long packed) { return (int) (packed >>> 32) - 1000; }
private static int unpackMax(long packed) { return (int) packed - 1000; }
```

Both min and max are packed into a single 64-bit `long` to halve memory usage on the hot path.
`+1000` is applied to shift the range (temperatures go down to -99.9 -> -999 as integer),
ensuring no negative values break the bit layout when packed.

---

### `mergeIntoResults()` - Final Aggregation

```java
for (int i = 0; i < STATS_ARRAY_SIZE; i += ENTRY_STEPS) {
    if (table[i + 2] == 0) continue;
    // ...
    String name = new String(bytes, StandardCharsets.UTF_8);
    results.computeIfAbsent(name, k -> new StationStats())
           .update(min, max, table[i + 1], (int) table[i + 2]);
}
```

This is the **only place in the entire solution where `String` objects are allocated**.
All other name handling was done via raw byte offsets and length comparisons.
Thread-local tables are merged into a global `TreeMap` (sorted by station name automatically).

---

### `printResults()` - Output Formatting

```java
double mean = Math.round((double) s.sum / s.count) / 10.0;
sb.append(s.min / 10.0).append('/').append(mean).append('/').append(s.max / 10.0);
```

Temperatures stored as fixed-point integers are converted back to one-decimal-place doubles
here. `Math.round()` handles rounding exactly as required by the challenge spec.

---

## License

This solution is derived from the 1BRC challenge template and is licensed under the
[Apache License 2.0](https://www.apache.org/licenses/LICENSE-2.0) in accordance with the
original challenge terms.

Original challenge: © 2023 Gunnar Morling -
[https://github.com/gunnarmorling/1brc](https://github.com/gunnarmorling/1brc)
