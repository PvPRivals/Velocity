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
import com.velocitypowered.proxy.connection.MinecraftSessionHandler;
import com.velocitypowered.proxy.protocol.MinecraftPacket;
import com.velocitypowered.proxy.protocol.ProtocolUtils;
import com.velocitypowered.proxy.protocol.ProtocolUtils.Direction;
import com.velocitypowered.proxy.protocol.util.DeferredByteBufHolder;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import java.util.UUID;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Tracks, untracks or updates a waypoint of the locator bar. Only the operation and the waypoint
 * are parsed, everything following them is kept as is.
 */
public class TrackedWaypointPacket extends DeferredByteBufHolder implements MinecraftPacket {

  public static final int TRACK = 0;
  public static final int UNTRACK = 1;

  private static final String DEFAULT_ICON_STYLE = "minecraft:default";
  private static final int EMPTY_TYPE = 0;

  private int operation;
  private @Nullable WaypointId id;

  public TrackedWaypointPacket() {
    super(Unpooled.EMPTY_BUFFER);
  }

  /**
   * Creates a packet that untracks a waypoint.
   *
   * @param id the waypoint to untrack
   * @return the packet
   */
  public static TrackedWaypointPacket untrack(WaypointId id) {
    final ByteBuf waypoint = Unpooled.buffer();
    ProtocolUtils.writeString(waypoint, DEFAULT_ICON_STYLE);
    waypoint.writeBoolean(false); // no color
    ProtocolUtils.writeVarInt(waypoint, EMPTY_TYPE);

    final TrackedWaypointPacket packet = new TrackedWaypointPacket();
    packet.operation = UNTRACK;
    packet.id = id;
    packet.replace(waypoint);
    return packet;
  }

  public int getOperation() {
    return operation;
  }

  public @Nullable WaypointId getId() {
    return id;
  }

  @Override
  public void decode(ByteBuf buf, Direction direction, ProtocolVersion version) {
    this.operation = ProtocolUtils.readVarInt(buf);
    this.id = buf.readBoolean()
        ? new WaypointId(ProtocolUtils.readUuid(buf), null)
        : new WaypointId(null, ProtocolUtils.readString(buf));
    this.replace(buf.readRetainedSlice(buf.readableBytes()));
  }

  @Override
  public void encode(ByteBuf buf, Direction direction, ProtocolVersion version) {
    if (id == null) {
      throw new IllegalStateException("No waypoint specified.");
    }
    ProtocolUtils.writeVarInt(buf, operation);
    buf.writeBoolean(id.uuid() != null);
    if (id.uuid() != null) {
      ProtocolUtils.writeUuid(buf, id.uuid());
    } else {
      ProtocolUtils.writeString(buf, id.name());
    }
    buf.writeBytes(content(), content().readerIndex(), content().readableBytes());
  }

  @Override
  public boolean handle(MinecraftSessionHandler handler) {
    return handler.handle(this);
  }

  /**
   * Identifies a waypoint, by either a UUID or a name.
   */
  public record WaypointId(@Nullable UUID uuid, @Nullable String name) {
  }
}
