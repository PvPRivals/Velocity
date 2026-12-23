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

import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.proxy.connection.MinecraftSessionHandler;
import com.velocitypowered.proxy.protocol.MinecraftPacket;
import com.velocitypowered.proxy.protocol.ProtocolUtils;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import java.util.zip.DataFormatException;

/**
 * A cached chunk on its way to a player. It is a packet so session handlers forward it like any
 * other, but it is already encoded and compressed: the encoder passes it on, and the compressor
 * writes its frame.
 */
public final class CachedChunkPacket implements MinecraftPacket {

  private final CachedChunk chunk;
  private final byte[] prefix;

  CachedChunkPacket(CachedChunk chunk, byte[] prefix) {
    this.chunk = chunk;
    this.prefix = prefix;
  }

  /**
   * Writes the finished frame, which only has to be encrypted.
   *
   * @param alloc the allocator to use
   * @return the frame
   * @throws DataFormatException if the packet is too long
   */
  public ByteBuf writeFrame(ByteBufAllocator alloc) throws DataFormatException {
    return chunk.writeFrame(alloc, prefix);
  }

  @Override
  public void decode(ByteBuf buf, ProtocolUtils.Direction direction, ProtocolVersion version) {
    throw new UnsupportedOperationException("Cached chunks are never decoded");
  }

  @Override
  public void encode(ByteBuf buf, ProtocolUtils.Direction direction, ProtocolVersion version) {
    throw new UnsupportedOperationException("Cached chunks are already encoded");
  }

  @Override
  public boolean handle(MinecraftSessionHandler handler) {
    return false; // forward
  }
}
