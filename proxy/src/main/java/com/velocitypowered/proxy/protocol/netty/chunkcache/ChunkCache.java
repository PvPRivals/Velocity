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

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * The chunks servers told the proxy to cache, shared by all players and servers. Only the content of
 * their packets is cached, without the position, so equal chunks are only kept once, wherever they
 * are. The content is what the player's version gets.
 */
public final class ChunkCache {

  private static final int ENTRY_OVERHEAD_BYTES = 128;
  // Drops the chunks of maps and server versions which are not in use anymore
  private static final Duration UNUSED_EXPIRY = Duration.ofHours(1);

  // Servers remember what they sent to which cache, a restarted proxy has an empty one
  private final UUID id = UUID.randomUUID();
  private final Cache<Key, CachedChunk> chunks;
  // Who waits for the chunks which were requested from a server
  private final ConcurrentHashMap<Key, List<Consumer<CachedChunk>>> waiting =
      new ConcurrentHashMap<>();

  /**
   * Creates an empty cache.
   *
   * @param maximumBytes how much memory the chunks may take
   */
  public ChunkCache(long maximumBytes) {
    this.chunks = Caffeine.newBuilder()
        .maximumWeight(maximumBytes)
        .weigher((Key key, CachedChunk chunk) -> ENTRY_OVERHEAD_BYTES + chunk.size())
        .expireAfterAccess(UNUSED_EXPIRY)
        .build();
  }

  public UUID getId() {
    return id;
  }

  @Nullable CachedChunk get(Key key) {
    return chunks.getIfPresent(key);
  }

  /**
   * Caches a chunk and hands it to everyone waiting for it.
   */
  void put(Key key, CachedChunk chunk) {
    chunks.put(key, chunk);
    List<Consumer<CachedChunk>> waiters = waiting.remove(key);
    if (waiters != null) {
      waiters.forEach(waiter -> waiter.accept(chunk));
    }
  }

  /**
   * Waits for a chunk which was not cached. The waiter is called right away if it is by now, and
   * otherwise once any server sent it, on the thread of the connection it was sent to.
   *
   * @return whether the chunk has to be requested, which is not the case if someone else waits for
   *     it already
   */
  boolean await(Key key, Consumer<CachedChunk> waiter) {
    boolean[] first = new boolean[1];
    CachedChunk[] present = new CachedChunk[1];
    waiting.compute(key, (k, waiters) -> {
      // Chunks are cached before their waiters are removed, so this misses none
      present[0] = chunks.getIfPresent(key);
      if (present[0] != null) {
        return waiters;
      }
      first[0] = waiters == null;
      List<Consumer<CachedChunk>> updated = waiters != null ? waiters : new ArrayList<>(4);
      updated.add(waiter);
      return updated;
    });
    if (present[0] != null) {
      waiter.accept(present[0]);
    }
    return first[0];
  }

  void stopWaiting(Key key, Consumer<CachedChunk> waiter) {
    waiting.computeIfPresent(key, (k, waiters) -> {
      waiters.remove(waiter);
      return waiters.isEmpty() ? null : waiters;
    });
  }

  /**
   * Identifies the content of a chunk packet.
   *
   * @param hash the server's hash of the content
   * @param length the length of the content
   * @param compressed whether it is kept compressed, which 1.7 clients do not support
   */
  record Key(long hash, int length, boolean compressed) {
  }
}
