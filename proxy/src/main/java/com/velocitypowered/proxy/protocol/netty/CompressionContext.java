/*
 * Copyright (C) 2026 Velocity Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.velocitypowered.proxy.protocol.netty;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.util.concurrent.FastThreadLocal;
import io.papermc.crumple.Crumple;
import io.papermc.crumple.compression.CrumpleCompressor;
import java.util.zip.DataFormatException;
import org.jspecify.annotations.Nullable;

/**
 * Per-thread compression state, shared by every connection whose pipeline runs on that thread.
 *
 * <p>A channel's compression handlers only ever run on its event loop, and a compressor call
 * never re-enters the pipeline, so all connections on one event loop can share a compressor
 * instead of each allocating their own zlib/libdeflate state. Compressed output is likewise
 * produced in a reusable scratch buffer, so the encoder can allocate an exactly-sized buffer for
 * each packet instead of one as large as the uncompressed packet.
 */
final class CompressionContext {

  /**
   * The largest packet length a 21-bit (3 byte) VarInt frame length can describe. Any packet whose
   * compressed data alone reaches this size can never be sent.
   */
  static final int MAX_PACKET_LENGTH = (1 << 21) - 1;

  private static final int INITIAL_SCRATCH_SIZE = 8192;
  // A little more than MAX_PACKET_LENGTH, so libdeflate's end-of-output padding can never cause a
  // packet that does fit in a frame to be rejected.
  private static final int MAX_SCRATCH_SIZE = MAX_PACKET_LENGTH + 64;
  private static final int MIN_LEVEL = -1;
  private static final int MAX_LEVEL = 9;

  private static final FastThreadLocal<CompressionContext> CONTEXTS = new FastThreadLocal<>() {
    @Override
    protected CompressionContext initialValue() {
      return new CompressionContext();
    }

    @Override
    protected void onRemoval(CompressionContext context) {
      context.close();
    }
  };

  // Indexed by level - MIN_LEVEL. Usually only one entry is populated, but connections set up
  // before and after a config reload may use different levels.
  private final @Nullable CrumpleCompressor[] compressors =
      new CrumpleCompressor[MAX_LEVEL - MIN_LEVEL + 1];
  private @Nullable ByteBuf scratch;

  private CompressionContext() {
  }

  /**
   * Returns the compression context for the current thread.
   *
   * @return the current thread's context
   */
  static CompressionContext current() {
    return CONTEXTS.get();
  }

  /**
   * Decompresses {@code source} into {@code destination}, as
   * {@link CrumpleCompressor#inflate(ByteBuf, ByteBuf, int)}.
   */
  void inflate(int level, ByteBuf source, ByteBuf destination, int uncompressedSize)
      throws DataFormatException {
    CrumpleCompressor compressor = compressor(level);
    try {
      compressor.inflate(source, destination, uncompressedSize);
    } catch (Throwable t) {
      // The compressor is shared, so don't let a failure leave it in an unknown state.
      discard(level);
      throw t;
    }
  }

  /**
   * Compresses the readable bytes of {@code source} into this thread's scratch buffer. The
   * returned buffer is owned by this context: it must not be released or retained, and its
   * contents are only valid until the next call on this thread.
   *
   * @param alloc the allocator to use if the scratch buffer needs to be (re)allocated
   * @param level the compression level
   * @param source the data to compress
   * @return the scratch buffer, containing just the compressed data
   * @throws DataFormatException if compression fails, or the compressed data would be too large
   *     to ever fit in a packet
   */
  ByteBuf deflate(ByteBufAllocator alloc, int level, ByteBuf source) throws DataFormatException {
    CrumpleCompressor compressor = compressor(level);
    ByteBuf scratch = this.scratch;
    if (scratch == null) {
      scratch = newScratch(alloc, compressor);
      this.scratch = scratch;
    }
    scratch.clear();
    // Reserve enough room for incompressible input up front, so libdeflate doesn't run out of
    // space and have to compress the whole packet again. The scratch buffer can't grow past
    // MAX_SCRATCH_SIZE, so an oversized packet fails after at most one more attempt instead of
    // being compressed again into ever larger buffers.
    scratch.ensureWritable((int) Math.min(compressBound(source.readableBytes()),
        MAX_SCRATCH_SIZE));
    try {
      compressor.deflate(source, scratch);
    } catch (Throwable t) {
      // The compressor is shared, so don't let a failure leave it in an unknown state.
      discard(level);
      if ((t instanceof IndexOutOfBoundsException || t instanceof IllegalArgumentException)
          && scratch.capacity() == scratch.maxCapacity()) {
        // The compressor tried to grow the scratch buffer past its maximum capacity.
        DataFormatException e = new DataFormatException("Packet is too large: over "
            + MAX_PACKET_LENGTH + " bytes after compression");
        e.initCause(t);
        throw e;
      }
      throw t;
    }
    return scratch;
  }

  private static ByteBuf newScratch(ByteBufAllocator alloc, CrumpleCompressor compressor) {
    return switch (compressor.bufferPreference()) {
      case HEAP_REQUIRED, HEAP_PREFERRED -> alloc.heapBuffer(INITIAL_SCRATCH_SIZE, MAX_SCRATCH_SIZE);
      case DIRECT_PREFERRED, DIRECT_REQUIRED ->
          alloc.directBuffer(INITIAL_SCRATCH_SIZE, MAX_SCRATCH_SIZE);
    };
  }

  private CrumpleCompressor compressor(int level) {
    if (level < MIN_LEVEL || level > MAX_LEVEL) {
      throw new IllegalArgumentException("Invalid compression level " + level);
    }
    CrumpleCompressor compressor = compressors[level - MIN_LEVEL];
    if (compressor == null) {
      compressor = Crumple.compress().factory().create(level);
      compressors[level - MIN_LEVEL] = compressor;
    }
    return compressor;
  }

  private void discard(int level) {
    CrumpleCompressor compressor = compressors[level - MIN_LEVEL];
    compressors[level - MIN_LEVEL] = null;
    if (compressor != null) {
      compressor.close();
    }
  }

  private void close() {
    for (int level = MIN_LEVEL; level <= MAX_LEVEL; level++) {
      discard(level);
    }
    if (scratch != null) {
      scratch.release();
      scratch = null;
    }
  }

  /**
   * An upper bound on the zlib-wrapped deflate output for {@code length} input bytes, at least
   * as large as both {@code libdeflate_zlib_compress_bound} and zlib's {@code deflateBound}.
   *
   * <p>libdeflate's bound is {@code length + 5 * ceil(length / MIN_BLOCK_LENGTH)} (5 bytes per
   * stored block, with {@code MIN_BLOCK_LENGTH} of 5000 or more), plus 6 bytes of zlib header
   * and trailer, plus up to 9 bytes of end padding in older versions. {@code length / 256} and
   * 64 bytes of slack cover all of that, so incompressible input never runs out of room.
   */
  private static long compressBound(int length) {
    return (long) length + (length >>> 8) + 64;
  }
}
