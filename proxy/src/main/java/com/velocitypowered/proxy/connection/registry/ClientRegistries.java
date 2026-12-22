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

package com.velocitypowered.proxy.connection.registry;

import com.google.common.collect.Interner;
import com.google.common.collect.Interners;
import com.velocitypowered.api.network.ProtocolVersion;
import com.velocitypowered.proxy.protocol.ProtocolUtils;
import com.velocitypowered.proxy.protocol.packet.config.ActiveFeaturesPacket;
import com.velocitypowered.proxy.protocol.packet.config.KnownPacksPacket;
import com.velocitypowered.proxy.protocol.packet.config.KnownPacksPacket.KnownPack;
import com.velocitypowered.proxy.protocol.packet.config.RegistrySyncPacket;
import com.velocitypowered.proxy.protocol.packet.config.TagsUpdatePacket;
import io.netty.buffer.ByteBuf;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.nbt.BinaryTag;
import net.kyori.adventure.nbt.BinaryTagIO;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The registries, tags and features a server configures a 1.20.5+ client with. They are compared
 * parsed, because servers do not write maps in a stable order.
 *
 * @param knownPacks the data packs the server asked the client about
 * @param features the enabled feature flags
 * @param registries the entries of every synchronized registry, in the order of their IDs
 * @param tags the IDs in every tag of every registry
 */
public record ClientRegistries(List<KnownPack> knownPacks, Set<Key> features,
                               Map<String, List<Entry>> registries,
                               Map<String, Map<String, IntList>> tags) {

  private static final Logger logger = LogManager.getLogger(ClientRegistries.class);

  // Players on the same kind of server share one instance.
  private static final Interner<ClientRegistries> INTERNER = Interners.newWeakInterner();

  private static final String BIOME_REGISTRY = "minecraft:worldgen/biome";
  // Says where structures generate, which the client never reads.
  private static final String STRUCTURE_BIOME_TAG_PREFIX = "minecraft:has_structure/";

  /**
   * Checks whether a client configured with these registries understands a server that would
   * configure it with the given ones. The server's registries may lack entries at the end, as the
   * IDs of the others stay the same.
   *
   * @param server the registries of the server
   * @return whether the client can join the server without being reconfigured
   */
  public boolean covers(ClientRegistries server) {
    if (this == server) {
      return true;
    }
    if (!knownPacks.equals(server.knownPacks) || !features.equals(server.features)
        || !registries.keySet().equals(server.registries.keySet())
        || !tags.keySet().equals(server.tags.keySet())) {
      return false;
    }

    for (Map.Entry<String, List<Entry>> registry : server.registries.entrySet()) {
      final List<Entry> serverEntries = registry.getValue();
      final List<Entry> clientEntries = registries.get(registry.getKey());
      if (serverEntries.size() > clientEntries.size()
          || !clientEntries.subList(0, serverEntries.size()).equals(serverEntries)) {
        return false;
      }
      // Chunks store biome IDs with as many bits as the largest one needs.
      if (registry.getKey().equals(BIOME_REGISTRY)
          && bitsPerId(serverEntries.size()) != bitsPerId(clientEntries.size())) {
        return false;
      }
    }

    for (Map.Entry<String, Map<String, IntList>> registry : server.tags.entrySet()) {
      final List<Entry> serverEntries = server.registries.get(registry.getKey());
      if (!coversTags(registry.getKey(), registry.getValue(),
          serverEntries == null ? Integer.MAX_VALUE : serverEntries.size())) {
        return false;
      }
    }
    return true;
  }

  private boolean coversTags(String registry, Map<String, IntList> serverTags, int entryCount) {
    final Map<String, IntList> clientTags = tags.get(registry);
    if (!clientTags.keySet().containsAll(serverTags.keySet())) {
      return false;
    }
    for (Map.Entry<String, IntList> tag : clientTags.entrySet()) {
      if (registry.equals(BIOME_REGISTRY) && tag.getKey().startsWith(STRUCTURE_BIOME_TAG_PREFIX)) {
        continue;
      }
      if (!coversIds(tag.getValue(), serverTags.getOrDefault(tag.getKey(), IntList.of()),
          entryCount)) {
        return false;
      }
    }
    return true;
  }

  private static boolean coversIds(IntList clientIds, IntList serverIds, int entryCount) {
    int matched = 0;
    for (int i = 0; i < clientIds.size(); i++) {
      final int id = clientIds.getInt(i);
      if (id >= entryCount) {
        continue; // the server does not have this entry
      }
      if (matched == serverIds.size() || serverIds.getInt(matched) != id) {
        return false;
      }
      matched++;
    }
    return matched == serverIds.size();
  }

  private static int bitsPerId(int size) {
    return Integer.SIZE - Integer.numberOfLeadingZeros(size - 1);
  }

  /**
   * An entry of a synchronized registry.
   *
   * @param id the identifier of the entry
   * @param data the data of the entry, or {@code null} if the client takes it from a known pack
   */
  public record Entry(String id, @Nullable BinaryTag data) {
  }

  /**
   * Collects the registries from the packets of a configuration phase.
   */
  public static final class Recorder {

    private final ProtocolVersion version;
    private final Map<String, List<Entry>> registries = new HashMap<>();
    private final Map<String, Map<String, IntList>> tags = new HashMap<>();
    private @Nullable List<KnownPack> knownPacks;
    private @Nullable Set<Key> features;
    private boolean failed;

    public Recorder(ProtocolVersion version) {
      this.version = version;
    }

    public void record(KnownPacksPacket packet) {
      knownPacks = List.copyOf(packet.getPacks());
    }

    public void record(ActiveFeaturesPacket packet) {
      features = Set.copyOf(Arrays.asList(packet.getActiveFeatures()));
    }

    /**
     * Records the tags of a server.
     *
     * @param packet the packet
     */
    public void record(TagsUpdatePacket packet) {
      packet.getTags().forEach((registry, registryTags) -> {
        final Map<String, IntList> parsed = new HashMap<>();
        registryTags.forEach((tag, ids) -> parsed.put(tag, IntArrayList.wrap(ids)));
        tags.put(registry, parsed);
      });
    }

    /**
     * Records the entries of a registry.
     *
     * @param packet the packet, which can still be read afterwards
     */
    public void record(RegistrySyncPacket packet) {
      final ByteBuf buf = packet.content().duplicate();
      try {
        final String registry = ProtocolUtils.readString(buf);
        final int size = ProtocolUtils.readVarInt(buf);
        final List<Entry> entries = new ArrayList<>();
        for (int i = 0; i < size; i++) {
          final String id = ProtocolUtils.readString(buf);
          entries.add(new Entry(id, buf.readBoolean()
              ? ProtocolUtils.readBinaryTag(buf, version, BinaryTagIO.reader()) : null));
        }
        failed |= registries.put(registry, entries) != null;
      } catch (RuntimeException e) {
        logger.warn("Unable to read a synchronized registry", e);
        failed = true;
      }
    }

    /**
     * Returns the recorded registries.
     *
     * @return the registries, or {@code null} if the server did not send all of them
     */
    public @Nullable ClientRegistries build() {
      if (failed || knownPacks == null || features == null || registries.isEmpty()
          || tags.isEmpty()) {
        return null;
      }
      return INTERNER.intern(new ClientRegistries(knownPacks, features, registries, tags));
    }
  }
}
