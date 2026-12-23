/*
 * Copyright (C) 2018-2023 Velocity Contributors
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

import com.velocitypowered.proxy.protocol.ProtocolUtils;
import com.velocitypowered.proxy.protocol.netty.chunkcache.CachedChunkPacket;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import io.netty.handler.codec.MessageToMessageEncoder;
import io.papermc.crumple.Crumple;
import io.papermc.crumple.CrumpleBuffers;
import java.util.List;
import java.util.zip.DataFormatException;

/**
 * Handler for compressing Minecraft packets and prepending their length.
 *
 * <p>Compression uses the event loop's shared {@link CompressionContext}: the packet is
 * compressed into a reusable scratch buffer and then copied into a buffer of exactly the right
 * size, so a large packet doesn't need a buffer as big as its uncompressed size.
 */
public class MinecraftCompressorAndLengthEncoder extends MessageToMessageEncoder<ByteBuf> {

  private int threshold;
  private final int level;

  /**
   * Creates a new encoder.
   *
   * @param threshold the compression threshold
   * @param level the compression level
   */
  public MinecraftCompressorAndLengthEncoder(int threshold, int level) {
    this.threshold = threshold;
    this.level = level;
  }

  @Override
  public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise)
      throws Exception {
    if (msg instanceof CachedChunkPacket chunk) {
      ctx.write(chunk.writeFrame(ctx.alloc()), promise);
    } else {
      super.write(ctx, msg, promise);
    }
  }

  @Override
  protected void encode(ChannelHandlerContext ctx, ByteBuf msg, List<Object> out)
      throws Exception {
    int uncompressed = msg.readableBytes();
    if (!isCompressed(uncompressed)) {
      // Under the threshold, there is nothing to do.
      int packetLength = uncompressed + 1;
      checkPacketLength(packetLength);
      ByteBuf buf = CrumpleBuffers.preferredBuffer(ctx.alloc(), Crumple.cipher(),
          ProtocolUtils.varIntBytes(packetLength) + packetLength);
      ProtocolUtils.writeVarInt(buf, packetLength);
      buf.writeByte(0);
      buf.writeBytes(msg);
      out.add(buf);
    } else {
      out.add(handleCompressed(ctx, msg));
    }
  }

  private ByteBuf handleCompressed(ChannelHandlerContext ctx, ByteBuf msg)
      throws DataFormatException {
    int uncompressed = msg.readableBytes();
    ByteBuf compressed = compress(ctx.alloc(), msg);

    // The compressed data is only valid until the next deflate() on this thread, so copy it out
    // before doing anything else.
    int packetLength = ProtocolUtils.varIntBytes(uncompressed) + compressed.readableBytes();
    checkPacketLength(packetLength);
    ByteBuf buf = CrumpleBuffers.preferredBuffer(ctx.alloc(), Crumple.cipher(),
        ProtocolUtils.varIntBytes(packetLength) + packetLength);
    ProtocolUtils.writeVarInt(buf, packetLength);
    ProtocolUtils.writeVarInt(buf, uncompressed);
    buf.writeBytes(compressed);
    return buf;
  }

  /**
   * Returns whether packets of a length are sent compressed.
   *
   * @param length the uncompressed length of the packet
   * @return whether the packet is compressed
   */
  public boolean isCompressed(int length) {
    return length >= threshold;
  }

  /**
   * Compresses data like the packets of this connection.
   *
   * @param alloc the allocator to use
   * @param data the data to compress
   * @return the zlib stream, which is not owned by the caller and only valid until something else is
   *     compressed on this thread
   * @throws DataFormatException if the data can not be compressed or never fits in a packet
   */
  public ByteBuf compress(ByteBufAllocator alloc, ByteBuf data) throws DataFormatException {
    ByteBuf compatibleIn = CrumpleBuffers.ensureCompatible(alloc, Crumple.compress(), data);
    try {
      return CompressionContext.current().deflate(alloc, level, compatibleIn);
    } finally {
      compatibleIn.release();
    }
  }

  /**
   * Checks that a packet fits in a frame.
   *
   * @param packetLength the length of the packet as it is sent
   * @throws DataFormatException if the packet is too long
   */
  public static void checkPacketLength(int packetLength) throws DataFormatException {
    // The length is sent as a VarInt of at most 3 bytes, which clients and servers enforce.
    if (packetLength > CompressionContext.MAX_PACKET_LENGTH) {
      throw new DataFormatException("Packet is too large: " + packetLength + " bytes, the"
          + " maximum is " + CompressionContext.MAX_PACKET_LENGTH);
    }
  }

  public void setThreshold(int threshold) {
    this.threshold = threshold;
  }
}
