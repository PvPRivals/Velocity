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

package com.velocitypowered.proxy.connection.backend;

import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.api.proxy.messages.ChannelIdentifier;
import com.velocitypowered.proxy.VelocityServer;
import com.velocitypowered.proxy.connection.ConnectionTypes;
import com.velocitypowered.proxy.connection.MinecraftConnection;
import com.velocitypowered.proxy.connection.MinecraftSessionHandler;
import com.velocitypowered.proxy.connection.client.ClientConfigSessionHandler;
import com.velocitypowered.proxy.connection.client.ClientPlaySessionHandler;
import com.velocitypowered.proxy.connection.client.ConnectedPlayer;
import com.velocitypowered.proxy.connection.registry.ClientRegistries;
import com.velocitypowered.proxy.connection.util.ConnectionMessages;
import com.velocitypowered.proxy.connection.util.ConnectionRequestResults;
import com.velocitypowered.proxy.connection.util.ConnectionRequestResults.Impl;
import com.velocitypowered.proxy.protocol.MinecraftPacket;
import com.velocitypowered.proxy.protocol.StateRegistry;
import com.velocitypowered.proxy.protocol.netty.AutoReadHolderHandler;
import com.velocitypowered.proxy.protocol.packet.ClientboundStoreCookiePacket;
import com.velocitypowered.proxy.protocol.packet.DisconnectPacket;
import com.velocitypowered.proxy.protocol.packet.KeepAlivePacket;
import com.velocitypowered.proxy.protocol.packet.PingIdentifyPacket;
import com.velocitypowered.proxy.protocol.packet.PluginMessagePacket;
import com.velocitypowered.proxy.protocol.packet.config.ActiveFeaturesPacket;
import com.velocitypowered.proxy.protocol.packet.config.ClientboundCustomReportDetailsPacket;
import com.velocitypowered.proxy.protocol.packet.config.ClientboundServerLinksPacket;
import com.velocitypowered.proxy.protocol.packet.config.FinishedUpdatePacket;
import com.velocitypowered.proxy.protocol.packet.config.KnownPacksPacket;
import com.velocitypowered.proxy.protocol.packet.config.RegistrySyncPacket;
import com.velocitypowered.proxy.protocol.packet.config.TagsUpdatePacket;
import com.velocitypowered.proxy.protocol.util.PluginMessageUtil;
import io.netty.util.ReferenceCountUtil;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Completes the configuration phase of a server on behalf of a player who is switching to it, so
 * that the client can stay in the PLAY state on its previous server until the new one is ready.
 *
 * <p>This only works if the client already has the registries of the new server and the server
 * asks for nothing that needs the client. Everything the server sends is held back until that is
 * known. Otherwise, the client is reconfigured after all and receives it through a regular
 * {@link ConfigSessionHandler}.
 */
public class SeamlessConfigSessionHandler implements MinecraftSessionHandler {

  private static final Logger logger = LogManager.getLogger(SeamlessConfigSessionHandler.class);

  private final VelocityServer server;
  private final VelocityServerConnection serverConn;
  private final CompletableFuture<Impl> resultFuture;
  private final ClientConfigSessionHandler clientConfigHandler;
  private final ClientRegistries.Recorder registryRecorder;
  private final Deque<MinecraftPacket> heldPackets = new ArrayDeque<>();
  private boolean knownPacksAnswered;
  private boolean reconfiguring;

  SeamlessConfigSessionHandler(VelocityServer server, VelocityServerConnection serverConn,
      CompletableFuture<Impl> resultFuture) {
    this.server = server;
    this.serverConn = serverConn;
    this.resultFuture = resultFuture;
    final ConnectedPlayer player = serverConn.getPlayer();
    this.clientConfigHandler = (ClientConfigSessionHandler) player.getConnection()
        .getSessionHandlerForRegistry(StateRegistry.CONFIG);
    this.registryRecorder = new ClientRegistries.Recorder(player.getProtocolVersion());
  }

  /**
   * Checks whether the player may be able to switch servers without being reconfigured.
   *
   * @param server the Velocity server instance
   * @param player the player
   * @return whether it is worth trying
   */
  static boolean canAttempt(VelocityServer server, ConnectedPlayer player) {
    return server.getConfiguration().isSkipReconfiguration()
        && player.getProtocolVersion().noLessThan(ProtocolVersion.MINECRAFT_1_20_5)
        && player.getConnection().getType() == ConnectionTypes.VANILLA
        && player.getConnection().getActiveSessionHandler() instanceof ClientPlaySessionHandler
        && player.getRegistries() != null;
  }

  @Override
  public void activated() {
    // Servers only start handshakes with mods whose channels are registered.
    final Set<ChannelIdentifier> channels = clientConfigHandler.getConfigChannels();
    if (!channels.isEmpty()) {
      final MinecraftConnection smc = serverConn.ensureConnected();
      smc.write(PluginMessageUtil.constructChannelsPacket(smc.getProtocolVersion(), channels));
    }
  }

  @Override
  public boolean beforeHandle() {
    if (!serverConn.isActive()) {
      // Obsolete connection
      serverConn.disconnect();
      return true;
    }
    return false;
  }

  @Override
  public boolean handle(KeepAlivePacket packet) {
    // The client can not answer this one, as it is not in the same state as the server.
    serverConn.ensureConnected().write(packet);
    return true;
  }

  @Override
  public boolean handle(PingIdentifyPacket packet) {
    if (reconfiguring) {
      return false; // has to stay in order with the packets the client is yet to receive
    }
    // Anticheats ping throughout this phase. Nothing before the ping has an effect on the client
    // that the server could observe, so it can be answered right away.
    serverConn.ensureConnected().write(packet);
    return true;
  }

  @Override
  public boolean handle(KnownPacksPacket packet) {
    registryRecorder.record(packet);
    hold(packet);
    if (reconfiguring) {
      return true;
    }

    // The client gives the same answer to the same question.
    final ClientRegistries clientRegistries = serverConn.getPlayer().getRegistries();
    final KnownPacksPacket answer = clientConfigHandler.getKnownPacksAnswer();
    if (clientRegistries != null && answer != null
        && clientRegistries.knownPacks().equals(packet.getPacks())) {
      serverConn.ensureConnected().write(answer);
      knownPacksAnswered = true;
    } else {
      reconfigureClient("different known packs");
    }
    return true;
  }

  @Override
  public boolean handle(ActiveFeaturesPacket packet) {
    registryRecorder.record(packet);
    hold(packet);
    return true;
  }

  @Override
  public boolean handle(RegistrySyncPacket packet) {
    registryRecorder.record(packet);
    hold(packet);
    return true;
  }

  @Override
  public boolean handle(TagsUpdatePacket packet) {
    registryRecorder.record(packet);
    hold(packet);
    return true;
  }

  @Override
  public boolean handle(ClientboundCustomReportDetailsPacket packet) {
    hold(packet);
    return true;
  }

  @Override
  public boolean handle(ClientboundServerLinksPacket packet) {
    hold(packet);
    return true;
  }

  @Override
  public boolean handle(ClientboundStoreCookiePacket packet) {
    hold(packet);
    return true;
  }

  @Override
  public boolean handle(PluginMessagePacket packet) {
    // A mod may have to answer this one in the CONFIG state, if the client has it. Otherwise, the
    // client can just as well receive the message in the PLAY state.
    if (isRegistered(clientConfigHandler.getConfigChannels(), packet)
        || isRegistered(serverConn.getPlayer().getClientsideChannels(), packet)) {
      return false;
    }
    if (server.getChannelRegistrar().getFromId(packet.getChannel()) != null) {
      // This one is for a plugin on the proxy, which has to be done with it before the server
      // continues.
      return new ConfigSessionHandler(server, serverConn, resultFuture).handle(packet);
    }
    hold(packet);
    return true;
  }

  @Override
  public boolean handle(FinishedUpdatePacket packet) {
    final ConnectedPlayer player = serverConn.getPlayer();
    final ClientRegistries clientRegistries = player.getRegistries();
    final ClientRegistries serverRegistries = registryRecorder.build();
    if (reconfiguring || clientRegistries == null || serverRegistries == null
        || !clientRegistries.covers(serverRegistries)
        || !(player.getConnection().getActiveSessionHandler() instanceof ClientPlaySessionHandler)) {
      hold(packet);
      reconfigureClient("different registries");
      return true;
    }

    // The previous server has to see the player leave before the new one sees them join.
    player.closeOpenBundle();
    final VelocityServerConnection existingConnection = player.getConnectedServer();
    if (existingConnection != null) {
      player.setConnectedServer(null);
      existingConnection.disconnect();
    }

    final MinecraftConnection smc = serverConn.ensureConnected();
    clientConfigHandler.sendClientInformation(serverConn);
    smc.write(FinishedUpdatePacket.INSTANCE);
    smc.setActiveSessionHandler(StateRegistry.PLAY,
        new TransitionSessionHandler(server, serverConn, resultFuture));

    // The server may still reconfigure the client later on.
    final ConfigSessionHandler configHandler =
        new ConfigSessionHandler(server, serverConn, resultFuture);
    smc.addSessionHandler(StateRegistry.CONFIG, configHandler);

    MinecraftPacket held;
    while ((held = heldPackets.poll()) != null) {
      if (!isRegistryData(held)) {
        held.handle(configHandler);
      }
      ReferenceCountUtil.release(held);
    }
    return true;
  }

  @Override
  public boolean handle(DisconnectPacket packet) {
    serverConn.disconnect();
    resultFuture.complete(ConnectionRequestResults.forDisconnect(packet, serverConn.getServer()));
    return true;
  }

  @Override
  public void handleGeneric(MinecraftPacket packet) {
    // Only the client can deal with this one, and possibly only in the CONFIG state.
    hold(packet);
    reconfigureClient(packet.getClass().getSimpleName());
  }

  @Override
  public void disconnected() {
    releaseHeldPackets();
    resultFuture.complete(ConnectionRequestResults.forDisconnect(
        ConnectionMessages.INTERNAL_SERVER_CONNECTION_ERROR, serverConn.getServer()));
  }

  private static boolean isRegistered(Collection<ChannelIdentifier> channels,
      PluginMessagePacket packet) {
    return channels.stream().anyMatch(channel -> channel.getId().equals(packet.getChannel()));
  }

  private static boolean isRegistryData(MinecraftPacket packet) {
    return packet instanceof KnownPacksPacket || packet instanceof ActiveFeaturesPacket
        || packet instanceof RegistrySyncPacket || packet instanceof TagsUpdatePacket;
  }

  private void hold(MinecraftPacket packet) {
    heldPackets.add(ReferenceCountUtil.retain(packet));
  }

  private void releaseHeldPackets() {
    MinecraftPacket held;
    while ((held = heldPackets.poll()) != null) {
      ReferenceCountUtil.release(held);
    }
  }

  /**
   * Moves the client to the CONFIG state after all. Packets that were already read keep being held
   * back until the client is ready for them.
   *
   * @param reason what the client is needed for
   */
  private void reconfigureClient(String reason) {
    if (reconfiguring) {
      return;
    }
    reconfiguring = true;
    logger.debug("Reconfiguring {} for {}: {}", serverConn.getPlayer().getUsername(),
        serverConn.getServerInfo().getName(), reason);

    final MinecraftConnection smc = serverConn.ensureConnected();
    final ConnectedPlayer player = serverConn.getPlayer();
    smc.setAutoReading(false);
    final CompletableFuture<Void> clientReady =
        player.getConnection().getActiveSessionHandler() instanceof ClientPlaySessionHandler handler
            ? handler.doSwitch() : CompletableFuture.completedFuture(null);
    clientReady.thenRunAsync(this::continueRegularly, smc.eventLoop()).exceptionally(ex -> {
      logger.error("Unable to switch to new server {} for {}",
          serverConn.getServerInfo().getName(), player.getUsername(), ex);
      player.disconnect(ConnectionMessages.INTERNAL_SERVER_CONNECTION_ERROR);
      resultFuture.completeExceptionally(ex);
      return null;
    });
  }

  private void continueRegularly() {
    if (!serverConn.isActive()) {
      // Obsolete connection
      serverConn.disconnect();
      releaseHeldPackets();
      return;
    }

    if (knownPacksAnswered) {
      clientConfigHandler.ignoreNextKnownPacksAnswer();
    }
    final MinecraftConnection smc = serverConn.ensureConnected();
    final ConfigSessionHandler configHandler =
        new ConfigSessionHandler(server, serverConn, resultFuture);
    smc.setActiveSessionHandler(StateRegistry.CONFIG, configHandler);

    // Handling some of the held packets pauses the connection, so they are read like new ones.
    smc.getChannel().pipeline().get(AutoReadHolderHandler.class).holdAgain(heldPackets);
    smc.setAutoReading(true);
  }
}
