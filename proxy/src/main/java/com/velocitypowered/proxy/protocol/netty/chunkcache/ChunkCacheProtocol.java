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
import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import it.unimi.dsi.fastutil.ints.IntList;

/**
 * The messages the proxy and our servers exchange about cached chunks. For them, a chunk packet is a
 * prefix, with its ID and position, and its content, which is the same wherever the chunk is. The
 * server decides where the content starts, as that depends on the version.
 *
 * <p>The messages are frames of their own between other packets, told apart by a packet ID no
 * Minecraft version uses, so they need no translation between versions. Neither side ever hands them
 * on: servers only send them to proxies that announced the cache in the forwarded player data, and
 * the proxy drops them if they come from a client.
 *
 * <p>The servers have a copy of this protocol: {@code ProxyChunkCache} in RivalsSpigot and
 * RivalsPaper.
 */
public final class ChunkCacheProtocol {

  /**
   * The profile property which announces the cache to servers. Its value is the ID of the cache and
   * the protocol version of the player, separated by a colon.
   */
  public static final String PROPERTY = "rivals-chunk-cache";

  // The packet ID, 0x1FFFFF as a VarInt
  private static final int MESSAGE_ID = 0xFFFF7F;
  private static final int MESSAGE_ID_BYTES = 3;

  /**
   * Stands for a chunk packet whose content the proxy should have: VarInt sequence, long hash of the
   * content, VarInt length of the content, prefix. The server keeps the packet until the proxy
   * answers.
   */
  static final int REFERENCE = 0;
  /**
   * A chunk packet to send on and to cache: long hash of the content, VarInt length of the prefix,
   * prefix, content.
   */
  static final int CHUNK = 1;
  /**
   * The answer to {@link #REQUEST}, which has no place in the order of the packets: long hash of the
   * content, content.
   */
  static final int REPLY = 2;

  /**
   * The proxy needs the packets behind references: VarInt count, VarInt sequences.
   */
  static final int REQUEST = 0;
  /**
   * The proxy has the packets behind references: VarInt count, VarInt sequences.
   */
  static final int RELEASE = 1;

  private ChunkCacheProtocol() {
  }

  /**
   * Returns whether a frame is one of these messages rather than a Minecraft packet.
   *
   * @param frame the frame
   * @return whether it is a message
   */
  public static boolean isMessage(ByteBuf frame) {
    return frame.readableBytes() > MESSAGE_ID_BYTES
        && frame.getUnsignedMedium(frame.readerIndex()) == MESSAGE_ID;
  }

  static int readType(ByteBuf message) {
    return message.skipBytes(MESSAGE_ID_BYTES).readByte();
  }

  static ByteBuf sequences(ByteBufAllocator alloc, int type, IntList sequences) {
    ByteBuf message = alloc.ioBuffer(MESSAGE_ID_BYTES + 1 + 5 + sequences.size() * 5);
    message.writeMedium(MESSAGE_ID).writeByte(type);
    ProtocolUtils.writeVarInt(message, sequences.size());
    for (int i = 0; i < sequences.size(); i++) {
      ProtocolUtils.writeVarInt(message, sequences.getInt(i));
    }
    return message;
  }
}
