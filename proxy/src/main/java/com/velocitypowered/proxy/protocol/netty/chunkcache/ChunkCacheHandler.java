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

import com.velocitypowered.proxy.network.Connections;
import com.velocitypowered.proxy.protocol.ProtocolUtils;
import com.velocitypowered.proxy.protocol.netty.MinecraftCompressorAndLengthEncoder;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.handler.codec.CorruptedFrameException;
import io.netty.util.ReferenceCountUtil;
import io.netty.util.concurrent.ScheduledFuture;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.ints.IntList;
import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.zip.DataFormatException;
import org.checkerframework.checker.nullness.qual.Nullable;

/**
 * Turns the chunk references a server sends back into chunks. It sits in front of the packet decoder
 * of the connection to the server, so everything behind it sees the packets as if the server had
 * sent the chunks in full.
 *
 * <p>If a chunk is not cached, it is requested from the server, and all packets after it wait until
 * it arrived. The chunks among them are looked up and requested in the meantime, so any number of
 * missing chunks take one round trip.
 *
 * <p>A chunk that was requested for another player already is waited for instead of requesting it
 * again. That player can be on a slow connection, another server or leave, so a player only relies
 * on it for a moment before requesting the chunk as well.
 */
public final class ChunkCacheHandler extends ChannelInboundHandlerAdapter {

  private static final long SHARED_REQUEST_NANOS = TimeUnit.MILLISECONDS.toNanos(100);

  private final ChunkCache cache;
  // Null for players without compression, like all on 1.7
  private final @Nullable MinecraftCompressorAndLengthEncoder encoder;
  // Starts with a chunk that did not arrive yet, or is empty
  private final Queue<Object> queue = new ArrayDeque<>();
  private final IntList requests = new IntArrayList();
  private final IntList releases = new IntArrayList();
  private @Nullable ScheduledFuture<?> sharedRequestTimeout;
  private boolean closed;

  private ChunkCacheHandler(ChunkCache cache,
      @Nullable MinecraftCompressorAndLengthEncoder encoder) {
    this.cache = cache;
    this.encoder = encoder;
  }

  /**
   * Adds the handler to a connection to a server. Compression must be set up by then.
   *
   * @param cache the cache
   * @param server the connection to the server
   * @param player the player's connection
   */
  public static void install(ChunkCache cache, Channel server, Channel player) {
    server.pipeline().addBefore(Connections.MINECRAFT_DECODER, Connections.CHUNK_CACHE,
        new ChunkCacheHandler(cache,
            player.pipeline().get(MinecraftCompressorAndLengthEncoder.class)));
  }

  @Override
  public void channelRead(ChannelHandlerContext ctx, Object msg) throws Exception {
    if (!(msg instanceof ByteBuf frame) || !ChunkCacheProtocol.isMessage(frame)) {
      forward(ctx, msg);
      return;
    }
    try {
      handleMessage(ctx, frame);
    } finally {
      frame.release();
    }
  }

  private void handleMessage(ChannelHandlerContext ctx, ByteBuf message)
      throws DataFormatException {
    int type = ChunkCacheProtocol.readType(message);
    switch (type) {
      case ChunkCacheProtocol.REFERENCE -> handleReference(ctx, message);
      case ChunkCacheProtocol.CHUNK -> {
        long hash = message.readLong();
        byte[] prefix = readPrefix(message, ProtocolUtils.readVarInt(message));
        forward(ctx, toMessage(ctx, cache(ctx, hash, message), prefix));
      }
      case ChunkCacheProtocol.REPLY -> cache(ctx, message.readLong(), message);
      default -> throw new CorruptedFrameException("Unknown chunk cache message " + type);
    }
  }

  private void handleReference(ChannelHandlerContext ctx, ByteBuf message) {
    int sequence = ProtocolUtils.readVarInt(message);
    ChunkCache.Key key = key(message.readLong(), ProtocolUtils.readVarInt(message));
    byte[] prefix = readPrefix(message, message.readableBytes());

    CachedChunk chunk = cache.get(key);
    if (chunk != null) {
      releases.add(sequence);
      forward(ctx, toMessage(ctx, chunk, prefix));
      return;
    }

    WaitingChunk waiting = new WaitingChunk(ctx, sequence, key, prefix);
    queue.add(waiting);
    if (cache.await(key, waiting)) {
      waiting.request();
    } else {
      scheduleSharedRequestTimeout(ctx, SHARED_REQUEST_NANOS);
    }
  }

  private static byte[] readPrefix(ByteBuf message, int length) {
    byte[] prefix = new byte[length];
    message.readBytes(prefix);
    return prefix;
  }

  /**
   * Caches the content a server sent, unless it is cached already.
   */
  private CachedChunk cache(ChannelHandlerContext ctx, long hash, ByteBuf content)
      throws DataFormatException {
    ChunkCache.Key key = key(hash, content.readableBytes());
    CachedChunk chunk = cache.get(key);
    if (chunk == null) {
      chunk = CachedChunk.create(ctx.alloc(), content, key.compressed() ? encoder : null);
    }
    cache.put(key, chunk);
    return chunk;
  }

  private ChunkCache.Key key(long hash, int length) {
    return new ChunkCache.Key(hash, length, encoder != null && encoder.isCompressed(length));
  }

  private static Object toMessage(ChannelHandlerContext ctx, CachedChunk chunk, byte[] prefix) {
    return chunk.isCompressed()
        ? new CachedChunkPacket(chunk, prefix)
        : chunk.writePacket(ctx.alloc(), prefix);
  }

  /**
   * Hands on a message, once the ones before it were.
   */
  private void forward(ChannelHandlerContext ctx, Object msg) {
    if (queue.isEmpty()) {
      ctx.fireChannelRead(msg);
    } else {
      queue.add(msg);
    }
  }

  /**
   * Hands on the queued messages up to the next chunk that did not arrive yet.
   */
  private void forwardQueued(ChannelHandlerContext ctx) {
    Object msg;
    while ((msg = queue.peek()) != null) {
      if (msg instanceof WaitingChunk waiting) {
        if (waiting.chunk == null) {
          return;
        }
        msg = toMessage(ctx, waiting.chunk, waiting.prefix);
      }
      queue.remove();
      ctx.fireChannelRead(msg);
    }
  }

  private void scheduleSharedRequestTimeout(ChannelHandlerContext ctx, long nanos) {
    if (sharedRequestTimeout == null) {
      sharedRequestTimeout = ctx.executor().schedule(() -> {
        sharedRequestTimeout = null;
        requestOverdue(ctx);
      }, nanos, TimeUnit.NANOSECONDS);
    }
  }

  /**
   * Requests the chunks which another player's request did not bring in time.
   */
  private void requestOverdue(ChannelHandlerContext ctx) {
    long now = System.nanoTime();
    for (Object msg : queue) {
      if (msg instanceof WaitingChunk waiting && waiting.chunk == null && !waiting.requested) {
        long remaining = SHARED_REQUEST_NANOS - (now - waiting.since);
        if (remaining > 0) {
          // The ones after it have waited even less
          scheduleSharedRequestTimeout(ctx, remaining);
          break;
        }
        waiting.request();
      }
    }
    sendMessages(ctx);
  }

  private void sendMessages(ChannelHandlerContext ctx) {
    if (requests.isEmpty() && releases.isEmpty()) {
      return;
    }
    // Past the packet encoder, but through the compressor
    ChannelHandlerContext encoderContext = ctx.pipeline().context(Connections.MINECRAFT_ENCODER);
    if (!requests.isEmpty()) {
      encoderContext.write(
          ChunkCacheProtocol.sequences(ctx.alloc(), ChunkCacheProtocol.REQUEST, requests));
      requests.clear();
    }
    if (!releases.isEmpty()) {
      encoderContext.write(
          ChunkCacheProtocol.sequences(ctx.alloc(), ChunkCacheProtocol.RELEASE, releases));
      releases.clear();
    }
    encoderContext.flush();
  }

  @Override
  public void channelReadComplete(ChannelHandlerContext ctx) {
    sendMessages(ctx);
    ctx.fireChannelReadComplete();
  }

  @Override
  public void channelInactive(ChannelHandlerContext ctx) {
    close();
    ctx.fireChannelInactive();
  }

  @Override
  public void handlerRemoved(ChannelHandlerContext ctx) {
    close();
  }

  private void close() {
    closed = true;
    if (sharedRequestTimeout != null) {
      sharedRequestTimeout.cancel(false);
      sharedRequestTimeout = null;
    }
    Object msg;
    while ((msg = queue.poll()) != null) {
      if (msg instanceof WaitingChunk waiting) {
        cache.stopWaiting(waiting.key, waiting);
      } else {
        ReferenceCountUtil.release(msg);
      }
    }
  }

  /**
   * The place in the queue of a chunk that was not cached.
   */
  private final class WaitingChunk implements Consumer<CachedChunk> {

    private final ChannelHandlerContext ctx;
    private final int sequence;
    private final ChunkCache.Key key;
    private final byte[] prefix;
    private final long since = System.nanoTime();
    private boolean requested;
    private @Nullable CachedChunk chunk;

    private WaitingChunk(ChannelHandlerContext ctx, int sequence, ChunkCache.Key key,
        byte[] prefix) {
      this.ctx = ctx;
      this.sequence = sequence;
      this.key = key;
      this.prefix = prefix;
    }

    private void request() {
      requested = true;
      requests.add(sequence);
    }

    @Override
    public void accept(CachedChunk chunk) {
      // Never right away: the chunk may have arrived on another connection of this event loop,
      // which must not run into the handlers of this one
      try {
        ctx.executor().execute(() -> arrived(chunk));
      } catch (RejectedExecutionException ignored) {
        // The event loop is shutting down.
      }
    }

    private void arrived(CachedChunk chunk) {
      if (closed) {
        return;
      }
      this.chunk = chunk;
      if (!requested) {
        // The server lets go of requested chunks as it sends them
        releases.add(sequence);
        sendMessages(ctx);
      }
      forwardQueued(ctx);
      ctx.fireChannelReadComplete();
    }
  }
}
