import React, { useEffect, useState } from 'react';
import { LayoutChangeEvent, Pressable, StyleSheet, Text, View } from 'react-native';
import { useSafeAreaInsets } from 'react-native-safe-area-context';
import { ActionButtons } from '../game/ActionButtons';
import { Joystick } from '../game/Joystick';
import { CHEF_COLORS, KitchenCanvas } from '../game/KitchenCanvas';
import { getFacingTile } from '../game/facing';
import { StationInfo } from '../game/StationInfo';
import { CONCURRENCY_TITLES } from '../game/ConcurrencyDetails';
import { OrderBar } from '../game/OrderBar';
import {
  isAudioMuted,
  startBackgroundMusic,
  stopBackgroundMusic,
  toggleAudioMute,
} from '../game/soundManager';
import { useGameStore } from '../store/useGameStore';
import type { ItemDto } from '../types/protocol';

function describeHeldItem(item: ItemDto | null | undefined): { label: string; readyToServe: boolean } | null {
  if (!item) {
    return null;
  }
  if (item.type === 'PLATE') {
    if (item.recipe) {
      const nice = item.recipe.replace('_', ' ');
      return { label: `${nice} → SERVE ▶`, readyToServe: true };
    }
    const list = (item.contents ?? []).map((c) => c.replace('CHOPPED_', '').replace('SLICED_', '').replace('COOKED_', ''));
    return {
      label: list.length > 0 ? `Plate: ${list.join(' + ')}` : 'Empty Plate',
      readyToServe: false,
    };
  }
  return { label: `Holding: ${item.type.replace('_', ' ')}`, readyToServe: false };
}

export const GameScreen: React.FC = () => {
  const insets = useSafeAreaInsets();
  const {
    playerId,
    gridW,
    gridH,
    stations,
    stationItems,
    players,
    orders,
    score,
    timeLeftMs,
    cleanPlates,
    washingPlates,
    toast,
    resuming,
    concurrencyNotice,
    openConcurrencyDetails,
    sendMove,
    sendInteract,
    sendChop,
    leaveRoom,
  } = useGameStore();

  const [canvasSize, setCanvasSize] = useState({ width: 0, height: 0 });
  const [muted, setMuted] = useState(isAudioMuted());

  useEffect(() => {
    startBackgroundMusic();
    return () => {
      stopBackgroundMusic();
    };
  }, []);

  const onCanvasLayout = (e: LayoutChangeEvent) => {
    const { width, height } = e.nativeEvent.layout;
    setCanvasSize({ width, height });
  };

  const localPlayer = players.find((p) => p.id === playerId);
  const highlight = localPlayer ? getFacingTile(localPlayer.x, localPlayer.y, localPlayer.facing) : null;
  const target = highlight && stations.find(
    (station) => station.x === highlight.tx && station.y === highlight.ty && station.type !== 'WALL',
  );
  const targetItem = target ? stationItems.find((item) => item.x === target.x && item.y === target.y) : undefined;
  const heldSummary = describeHeldItem(localPlayer?.heldItem);

  const leftPad = Math.max(16, insets.left);
  const rightPad = Math.max(16, insets.right);

  return (
    <View style={styles.root}>
      <OrderBar
        orders={orders}
        score={score}
        timeLeftMs={timeLeftMs}
        cleanPlates={cleanPlates}
        washingPlates={washingPlates}
      />

      <View style={[styles.stage, { paddingLeft: leftPad, paddingRight: rightPad, paddingBottom: Math.max(6, insets.bottom) }]}>
        <View style={styles.leftRail}>
          <View style={styles.utilButtons}>
            <Pressable accessibilityRole="button" accessibilityLabel="Leave room" style={styles.utilBtn} onPress={leaveRoom}>
              <Text style={styles.utilText}>✕</Text>
            </Pressable>
            <Pressable
              accessibilityRole="button"
              accessibilityLabel={muted ? 'Unmute' : 'Mute'}
              style={[styles.utilBtn, muted && styles.utilBtnMuted]}
              onPress={() => setMuted(toggleAudioMute())}
            >
              <Text style={styles.utilText}>{muted ? '🔇' : '🔊'}</Text>
            </Pressable>
          </View>

          <View style={styles.rosterAndJoystick}>
            <View style={styles.roster}>
              <Text style={styles.rosterTitle}>CHEFS</Text>
              {players.map((player) => (
                <View key={player.id} style={styles.rosterRow}>
                  <View style={[styles.chefDot, { backgroundColor: CHEF_COLORS[player.slot] }]} />
                  <Text style={styles.chefName} numberOfLines={1}>{player.name}</Text>
                  <Text style={styles.ping}>
                    {player.online === false ? 'Offline' : player.pingMs == null ? '—' : `${player.pingMs} ms`}
                  </Text>
                </View>
              ))}
            </View>
            <Joystick onMove={sendMove} />
          </View>
        </View>

        <View style={styles.center}>
          <View style={styles.canvasArea} onLayout={onCanvasLayout}>
            <KitchenCanvas
              width={canvasSize.width}
              height={canvasSize.height}
              gridW={gridW}
              gridH={gridH}
              stations={stations}
              stationItems={stationItems}
              players={players}
              localPlayerId={playerId}
              cleanPlates={cleanPlates}
              highlight={highlight}
            />

            {(toast || resuming) && (
              <View
                pointerEvents="none"
                style={[
                  styles.toast,
                  resuming ? styles.toastInfo
                    : toast?.tone === 'good' ? styles.toastGood
                      : toast?.tone === 'bad' ? styles.toastBad : styles.toastInfo,
                ]}
              >
                <Text style={styles.toastText}>{resuming ? 'Reconnecting to kitchen…' : toast?.text}</Text>
              </View>
            )}
          </View>

          <View style={styles.statusRow} pointerEvents="box-none">
            {heldSummary && (
              <View style={[styles.heldPill, heldSummary.readyToServe && styles.heldPillReady]}>
                <Text
                  numberOfLines={1}
                  style={[styles.heldText, heldSummary.readyToServe && styles.heldTextReady]}
                >
                  {heldSummary.label}
                </Text>
              </View>
            )}
            {concurrencyNotice && (
              <Pressable
                accessibilityRole="button"
                accessibilityLabel={`Concurrency details. ${CONCURRENCY_TITLES[concurrencyNotice.event]}`}
                style={styles.concurrencyPill}
                onPress={() => openConcurrencyDetails(concurrencyNotice)}
              >
                <Text numberOfLines={1} style={styles.concurrencyText}>
                  ⚡ {CONCURRENCY_TITLES[concurrencyNotice.event]} ›
                </Text>
              </Pressable>
            )}
          </View>
        </View>

        <View style={styles.rightRail} pointerEvents="box-none">
          {target && (
            <StationInfo station={target} item={targetItem} held={localPlayer?.heldItem ?? null} cleanPlates={cleanPlates} />
          )}
          <ActionButtons onInteract={sendInteract} onChopChange={sendChop} />
        </View>
      </View>
    </View>
  );
};

const styles = StyleSheet.create({
  root: {
    flex: 1,
    backgroundColor: '#14171D',
  },
  stage: {
    flex: 1,
    flexDirection: 'row',
    gap: 6,
  },
  leftRail: {
    width: 112,
    justifyContent: 'space-between',
    paddingVertical: 8,
  },
  rosterAndJoystick: {
    gap: 8,
  },
  roster: {
    borderRadius: 8,
    paddingHorizontal: 7,
    paddingVertical: 5,
    gap: 3,
    backgroundColor: '#212630',
  },
  rosterTitle: {
    color: '#B0BEC5',
    fontSize: 9,
    fontWeight: '800',
  },
  rosterRow: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 4,
  },
  chefDot: {
    width: 6,
    height: 6,
    borderRadius: 3,
  },
  chefName: {
    flex: 1,
    color: '#FFFFFF',
    fontSize: 10,
    fontWeight: '700',
  },
  ping: {
    color: '#B0BEC5',
    fontSize: 9,
    fontVariant: ['tabular-nums'],
  },
  center: {
    flex: 1,
  },
  canvasArea: {
    flex: 1,
  },
  rightRail: {
    width: 112,
    justifyContent: 'flex-end',
    paddingBottom: 8,
    gap: 8,
  },
  utilButtons: {
    flexDirection: 'row',
    gap: 8,
  },
  statusRow: {
    height: 30,
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'center',
    gap: 6,
  },
  concurrencyPill: {
    flexShrink: 1,
    borderRadius: 14,
    paddingHorizontal: 10,
    paddingVertical: 5,
    backgroundColor: '#FFD54F',
  },
  concurrencyText: {
    color: '#211800',
    fontSize: 11,
    fontWeight: '800',
  },
  utilBtn: {
    width: 32,
    height: 32,
    borderRadius: 16,
    backgroundColor: 'rgba(20, 23, 29, 0.8)',
    borderWidth: 1,
    borderColor: '#455A64',
    alignItems: 'center',
    justifyContent: 'center',
  },
  utilBtnMuted: {
    borderColor: '#EF5350',
  },
  utilText: {
    color: '#ECEFF1',
    fontWeight: '800',
    fontSize: 13,
  },
  heldPill: {
    flexShrink: 1,
    backgroundColor: 'rgba(18, 22, 28, 0.88)',
    borderRadius: 14,
    borderWidth: 1,
    borderColor: '#455A64',
    paddingHorizontal: 12,
    paddingVertical: 4,
  },
  heldPillReady: {
    backgroundColor: 'rgba(27, 94, 32, 0.94)',
    borderColor: '#69F0AE',
  },
  heldText: {
    color: '#FFFDE7',
    fontSize: 11,
    fontWeight: '800',
  },
  heldTextReady: {
    color: '#B9F6CA',
  },
  toast: {
    position: 'absolute',
    top: 8,
    alignSelf: 'center',
    paddingHorizontal: 14,
    paddingVertical: 6,
    borderRadius: 16,
  },
  toastGood: {
    backgroundColor: 'rgba(46, 125, 50, 0.94)',
  },
  toastBad: {
    backgroundColor: 'rgba(198, 40, 40, 0.94)',
  },
  toastInfo: {
    backgroundColor: 'rgba(38, 50, 56, 0.94)',
  },
  toastText: {
    color: '#FFFFFF',
    fontWeight: '800',
    fontSize: 12,
  },
});
