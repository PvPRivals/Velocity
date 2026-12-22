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

package com.velocitypowered.proxy.connection.client;

import com.velocitypowered.proxy.connection.MinecraftConnection;
import com.velocitypowered.proxy.protocol.packet.BossBarPacket;
import com.velocitypowered.proxy.protocol.packet.ScoreboardEntryPacket;
import com.velocitypowered.proxy.protocol.packet.ScoreboardObjectivePacket;
import com.velocitypowered.proxy.protocol.packet.ScoreboardTeamPacket;
import com.velocitypowered.proxy.protocol.packet.TrackedWaypointPacket;
import com.velocitypowered.proxy.protocol.packet.TrackedWaypointPacket.WaypointId;
import com.velocitypowered.proxy.protocol.packet.chat.PlayerChatCompletionPacket;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;

/**
 * Tracks what the current server created on the client and only the configuration phase would
 * clear, so that it can be removed when the player switches servers without one.
 */
public final class ServerPlayState {

  private final Set<UUID> bossBars = new HashSet<>();
  private final Set<String> objectives = new HashSet<>();
  private final Set<String> teams = new HashSet<>();
  private final Set<WaypointId> waypoints = new HashSet<>();

  /**
   * Tracks a boss bar sent to the client.
   *
   * @param packet the packet
   */
  public void track(BossBarPacket packet) {
    if (packet.getAction() == BossBarPacket.ADD) {
      bossBars.add(packet.getUuid());
    } else if (packet.getAction() == BossBarPacket.REMOVE) {
      bossBars.remove(packet.getUuid());
    }
  }

  public void track(ScoreboardObjectivePacket packet) {
    track(objectives, packet);
  }

  public void track(ScoreboardTeamPacket packet) {
    track(teams, packet);
  }

  private static void track(Set<String> entries, ScoreboardEntryPacket packet) {
    if (packet.getAction() == ScoreboardEntryPacket.ADD) {
      entries.add(packet.getName());
    } else if (packet.getAction() == ScoreboardEntryPacket.REMOVE) {
      entries.remove(packet.getName());
    }
  }

  /**
   * Tracks a waypoint sent to the client.
   *
   * @param packet the packet
   */
  public void track(TrackedWaypointPacket packet) {
    if (packet.getOperation() == TrackedWaypointPacket.TRACK) {
      waypoints.add(packet.getId());
    } else if (packet.getOperation() == TrackedWaypointPacket.UNTRACK) {
      waypoints.remove(packet.getId());
    }
  }

  /**
   * Forgets everything, because the client is being reconfigured.
   */
  void clear() {
    bossBars.clear();
    objectives.clear();
    teams.clear();
    waypoints.clear();
  }

  /**
   * Removes everything from the client.
   *
   * @param connection the connection to the client
   */
  void removeFrom(MinecraftConnection connection) {
    for (UUID bossBar : bossBars) {
      final BossBarPacket packet = new BossBarPacket();
      packet.setUuid(bossBar);
      packet.setAction(BossBarPacket.REMOVE);
      connection.delayedWrite(packet);
    }
    for (String objective : objectives) {
      final ScoreboardObjectivePacket packet = new ScoreboardObjectivePacket();
      packet.setRemoval(objective);
      connection.delayedWrite(packet);
    }
    for (String team : teams) {
      final ScoreboardTeamPacket packet = new ScoreboardTeamPacket();
      packet.setRemoval(team);
      connection.delayedWrite(packet);
    }
    for (WaypointId waypoint : waypoints) {
      connection.delayedWrite(TrackedWaypointPacket.untrack(waypoint));
    }
    connection.delayedWrite(new PlayerChatCompletionPacket(new String[0],
        PlayerChatCompletionPacket.Action.SET));
    clear();
  }
}
