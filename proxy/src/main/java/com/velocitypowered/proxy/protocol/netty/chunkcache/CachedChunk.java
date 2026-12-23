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

package com.velocitypowered.proxy.protocol.netty.chunkcache;

import com.velocitypowered.proxy.protocol.ProtocolUtils;
import com.velocitypowered.proxy.protocol.netty.MinecraftCompressorAndLengthEncoder;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.ByteBufUtil;
import io.papermc.crumple.Crumple;
import io.papermc.crumple.CrumpleBuffers;
import java.util.zip.DataFormatException;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The content of a chunk packet, which can be sent for any position in the world without compressing
 * it again.
 *
 * <p>Packets start with a prefix, their ID and position, which is not part of the content but of the
 * same compressed data. So it goes into a stored deflate block, which holds it as it is, in front of
 * the compressed blocks with the content. That leaves the checksum at the end, which is combined from
 * those of the prefix and the content.
 */
final class CachedChunk {

  private static final int ZLIB_HEADER_BYTES = 2;
  private static final int CHECKSUM_BYTES = Integer.BYTES;
  private static final int STORED_BLOCK_HEADER_BYTES = 5;
  private static final int MAX_LENGTH_BYTES = 3;
  private static final int ADLER_MODULUS = 65521;

  // The deflate blocks with the content if it is compressed, otherwise the content
  private final byte[] data;
  private final boolean compressed;
  private final int zlibHeader;
  private final int contentLength;
  private final int contentChecksum;

  private CachedChunk(byte[] data, boolean compressed, int zlibHeader, int contentLength,
      int contentChecksum) {
    this.data = data;
    this.compressed = compressed;
    this.zlibHeader = zlibHeader;
    this.contentLength = contentLength;
    this.contentChecksum = contentChecksum;
  }

  /**
   * Creates a chunk from the content of its packet.
   *
   * @param content the content, which is not changed
   * @param encoder what compresses the packets of the player, or {@code null} to not compress it
   * @return the chunk
   */
  static CachedChunk create(ByteBufAllocator alloc, ByteBuf content,
      @Nullable MinecraftCompressorAndLengthEncoder encoder) throws DataFormatException {
    int contentLength = content.readableBytes();
    if (encoder == null) {
      return new CachedChunk(ByteBufUtil.getBytes(content), false, 0, contentLength, 0);
    }
    // Only valid until something else is compressed
    ByteBuf zlib = encoder.compress(alloc, content.slice());
    int start = zlib.readerIndex();
    byte[] blocks = ByteBufUtil.getBytes(zlib, start + ZLIB_HEADER_BYTES,
        zlib.readableBytes() - ZLIB_HEADER_BYTES - CHECKSUM_BYTES);
    return new CachedChunk(blocks, true, zlib.getUnsignedShort(start), contentLength,
        zlib.getInt(zlib.writerIndex() - CHECKSUM_BYTES));
  }

  boolean isCompressed() {
    return compressed;
  }

  int size() {
    return data.length;
  }

  /**
   * Writes the packet of a chunk that is not compressed.
   */
  ByteBuf writePacket(ByteBufAllocator alloc, byte[] prefix) {
    return alloc.ioBuffer(prefix.length + data.length).writeBytes(prefix).writeBytes(data);
  }

  /**
   * Writes the whole frame of a compressed chunk.
   */
  ByteBuf writeFrame(ByteBufAllocator alloc, byte[] prefix) throws DataFormatException {
    int packetLength = prefix.length + contentLength;
    int frameLength = ProtocolUtils.varIntBytes(packetLength) + ZLIB_HEADER_BYTES
        + STORED_BLOCK_HEADER_BYTES + prefix.length + data.length + CHECKSUM_BYTES;
    MinecraftCompressorAndLengthEncoder.checkPacketLength(frameLength);

    ByteBuf frame = CrumpleBuffers.preferredBuffer(alloc, Crumple.cipher(),
        MAX_LENGTH_BYTES + frameLength);
    ProtocolUtils.writeVarInt(frame, frameLength);
    ProtocolUtils.writeVarInt(frame, packetLength);
    frame.writeShort(zlibHeader);
    // A stored block that is not the last one, with its length and the complement of it
    frame.writeByte(0);
    frame.writeShortLE(prefix.length);
    frame.writeShortLE(~prefix.length);
    frame.writeBytes(prefix);
    frame.writeBytes(data);
    frame.writeInt(checksum(prefix));
    return frame;
  }

  /**
   * The Adler-32 checksum of the prefix followed by the content.
   */
  private int checksum(byte[] prefix) {
    int sum = 1;
    int sumOfSums = 0;
    // Far too short to overflow
    for (byte value : prefix) {
      sum += value & 0xFF;
      sumOfSums += sum;
    }
    // The checksum of the content started with a sum of 1 instead of this one, for each of its bytes
    int offset = sum - 1;
    int contentSum = contentChecksum & 0xFFFF;
    int contentSumOfSums = contentChecksum >>> 16;
    int combinedSum = (contentSum + offset) % ADLER_MODULUS;
    int combinedSumOfSums =
        (int) ((sumOfSums + contentSumOfSums + (long) contentLength * offset) % ADLER_MODULUS);
    return combinedSumOfSums << 16 | combinedSum;
  }
}
