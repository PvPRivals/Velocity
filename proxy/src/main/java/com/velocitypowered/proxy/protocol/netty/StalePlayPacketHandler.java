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

package com.velocitypowered.proxy.protocol.netty;

import com.velocitypowered.proxy.protocol.packet.ClientSettingsPacket;
import com.velocitypowered.proxy.protocol.packet.KeepAlivePacket;
import com.velocitypowered.proxy.protocol.packet.PingIdentifyPacket;
import com.velocitypowered.proxy.protocol.packet.PluginMessagePacket;
import com.velocitypowered.proxy.protocol.packet.ResourcePackResponsePacket;
import com.velocitypowered.proxy.protocol.packet.ServerboundCookieResponsePacket;
import com.velocitypowered.proxy.protocol.packet.config.FinishedUpdatePacket;
import com.velocitypowered.proxy.protocol.util.PluginMessageUtil;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.util.ReferenceCountUtil;

/**
 * Drops what the client still sent to its previous server after switching servers in the PLAY
 * state, such as movement and chat acknowledgements, which the new server would misinterpret.
 *
 * <p>The client is pinged right before it joins the new server, so everything it sends before
 * answering is outdated. The handler removes itself with the answer.
 */
public class StalePlayPacketHandler extends ChannelInboundHandlerAdapter {

  private int pingId;

  public StalePlayPacketHandler(int pingId) {
    this.pingId = pingId;
  }

  /**
   * Waits for another ping instead, because the client switched servers again.
   *
   * @param pingId the ID of the new ping
   */
  public void setPingId(int pingId) {
    this.pingId = pingId;
  }

  @Override
  public void channelRead(ChannelHandlerContext ctx, Object msg) {
    if (msg instanceof PingIdentifyPacket ping && ping.getId() == pingId) {
      ctx.pipeline().remove(this);
    } else if (isServerIndependent(msg)) {
      ctx.fireChannelRead(msg);
    } else {
      ReferenceCountUtil.release(msg);
    }
  }

  private static boolean isServerIndependent(Object msg) {
    if (msg instanceof PluginMessagePacket message) {
      return PluginMessageUtil.isRegister(message) || PluginMessageUtil.isUnregister(message)
          || PluginMessageUtil.isMcBrand(message);
    }
    return msg instanceof KeepAlivePacket
        || msg instanceof ClientSettingsPacket
        || msg instanceof ResourcePackResponsePacket
        || msg instanceof ServerboundCookieResponsePacket
        || msg instanceof FinishedUpdatePacket;
  }
}
