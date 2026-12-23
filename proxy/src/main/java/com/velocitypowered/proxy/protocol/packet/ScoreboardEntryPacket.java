/*
 * Copyright (C) 2018-2021 Velocity Contributors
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

package com.velocitypowered.proxy.protocol.packet;

import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.proxy.protocol.MinecraftPacket;
import com.velocitypowered.proxy.protocol.ProtocolUtils;
import com.velocitypowered.proxy.protocol.ProtocolUtils.Direction;
import com.velocitypowered.proxy.protocol.util.DeferredByteBufHolder;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

/**
 * Common format of the packets that manage named scoreboard entries. Only the name and the action
 * are parsed, everything following them is kept as is.
 */
public abstract class ScoreboardEntryPacket extends DeferredByteBufHolder
    implements MinecraftPacket {

  public static final byte ADD = 0;
  public static final byte REMOVE = 1;

  private String name = "";
  private byte action;

  protected ScoreboardEntryPacket() {
    super(Unpooled.EMPTY_BUFFER);
  }

  public String getName() {
    return name;
  }

  public byte getAction() {
    return action;
  }

  /**
   * Turns this packet into one that removes the entry with the given name.
   *
   * @param name the name of the entry
   */
  public void setRemoval(String name) {
    this.name = name;
    this.action = REMOVE;
  }

  @Override
  public void decode(ByteBuf buf, Direction direction, ProtocolVersion version) {
    this.name = ProtocolUtils.readString(buf);
    this.action = buf.readByte();
    this.replace(buf.readRetainedSlice(buf.readableBytes()));
  }

  @Override
  public void encode(ByteBuf buf, Direction direction, ProtocolVersion version) {
    ProtocolUtils.writeString(buf, name);
    buf.writeByte(action);
    buf.writeBytes(content(), content().readerIndex(), content().readableBytes());
  }

  @Override
  public int encodeSizeHint(Direction direction, ProtocolVersion version) {
    return ProtocolUtils.stringSizeHint(name) + 1 + content().readableBytes();
  }
}
