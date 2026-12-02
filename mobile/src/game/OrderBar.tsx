import React, { useState } from 'react';
import { ScrollView, StyleSheet, Text, View } from 'react-native';
import { useSafeAreaInsets } from 'react-native-safe-area-context';
import type { ItemType, OrderDto } from '../types/protocol';

interface OrderBarProps {
  orders: OrderDto[];
  score: number;
  timeLeftMs: number;
  cleanPlates: number;
  washingPlates: number;
}

const ING_BADGE: Record<string, { label: string; color: string }> = {
  BUN: { label: 'BUN', color: '#8E5017' },
  COOKED_PATTY: { label: 'PATTY', color: '#795548' },
  CHOPPED_LETTUCE: { label: 'LETTUCE', color: '#2E7D32' },
  CHOPPED_TOMATO: { label: 'TOMATO', color: '#B71C1C' },
  SLICED_CHEESE: { label: 'CHEESE', color: '#806000' },
};

const TICKET_WIDTH = 106;
const MIN_TICKET_WIDTH = 88;
const TICKET_GAP = 6;

function formatClock(ms: number): string {
  const totalSec = Math.max(0, Math.ceil(ms / 1000));
  const mins = Math.floor(totalSec / 60);
  const secs = totalSec % 60;
  return `${mins}:${secs < 10 ? '0' : ''}${secs}`;
}

export const OrderBar: React.FC<OrderBarProps> = ({
  orders,
  score,
  timeLeftMs,
  cleanPlates,
  washingPlates,
}) => {
  const insets = useSafeAreaInsets();
  const [orderViewportWidth, setOrderViewportWidth] = useState(0);
  const padLeft = Math.max(24, insets.left);
  const padRight = Math.max(24, insets.right);
  const ticketWidth =
    orderViewportWidth > 0 && orders.length > 0
      ? Math.min(
          TICKET_WIDTH,
          Math.max(
            MIN_TICKET_WIDTH,
            Math.floor((orderViewportWidth - TICKET_GAP * (orders.length - 1)) / orders.length),
          ),
        )
      : TICKET_WIDTH;

  return (
    <View style={[styles.bar, { paddingLeft: padLeft, paddingRight: padRight }]}>
      <ScrollView
        horizontal
        showsHorizontalScrollIndicator={false}
        style={styles.orders}
        contentContainerStyle={styles.ordersRow}
        onLayout={(event) => setOrderViewportWidth(event.nativeEvent.layout.width)}
      >
        {orders.length === 0 ? (
          <Text style={styles.waitingText}>Waiting for orders...</Text>
        ) : (
          orders.map((o) => {
            const ratio = o.durationMs > 0 ? Math.max(0, Math.min(1, o.remainingMs / o.durationMs)) : 0;
            const barColor = ratio > 0.5 ? '#43A047' : ratio > 0.25 ? '#FB8C00' : '#E53935';
            return (
              <View key={o.id} style={[styles.ticket, { width: ticketWidth }]}>
                <View style={styles.ticketHeader}>
                  <Text
                    style={styles.ticketTitle}
                    numberOfLines={1}
                    adjustsFontSizeToFit
                    minimumFontScale={0.72}
                  >
                    {o.name}
                  </Text>
                  <Text style={styles.ticketPts}>+{o.basePoints}</Text>
                </View>
                <View style={styles.ingRow}>
                  {o.ingredients.map((ing: ItemType, i) => {
                    const meta = ING_BADGE[ing] ?? { label: ing.replaceAll('_', ' '), color: '#455A64' };
                    return (
                      <View key={`${o.id}-${i}`} style={[styles.pill, { backgroundColor: meta.color }]}>
                        <Text style={styles.pillText}>{meta.label}</Text>
                      </View>
                    );
                  })}
                </View>
                <View style={styles.timerTrack}>
                  <View style={[styles.timerFill, { width: `${ratio * 100}%`, backgroundColor: barColor }]} />
                </View>
              </View>
            );
          })
        )}
      </ScrollView>

      <View style={styles.statsBox}>
        <View style={styles.statItem}>
          <Text style={styles.statLabel}>PLATES</Text>
          <Text style={styles.statVal}>
            {cleanPlates}/4{washingPlates > 0 ? ` · ${washingPlates} washing` : ''}
          </Text>
        </View>
        <View style={styles.statItem}>
          <Text style={styles.statLabel}>SCORE</Text>
          <Text style={styles.scoreVal}>{score}</Text>
        </View>
        <View style={[styles.clockPill, timeLeftMs < 20_000 && styles.clockUrgent]}>
          <Text style={styles.clockText}>{formatClock(timeLeftMs)}</Text>
        </View>
      </View>
    </View>
  );
};

const styles = StyleSheet.create({
  bar: {
    height: 60,
    backgroundColor: '#14171D',
    borderBottomWidth: 1,
    borderBottomColor: '#2B313D',
    flexDirection: 'row',
    alignItems: 'center',
    justifyContent: 'space-between',
    gap: 8,
  },
  orders: {
    flex: 1,
  },
  ordersRow: {
    alignItems: 'center',
    gap: TICKET_GAP,
  },
  waitingText: {
    color: '#90A4AE',
    fontSize: 12,
    fontStyle: 'italic',
  },
  ticket: {
    backgroundColor: '#FFFDF7',
    borderRadius: 6,
    paddingHorizontal: 6,
    paddingVertical: 4,
  },
  ticketHeader: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 3,
  },
  ticketTitle: {
    flex: 1,
    fontSize: 9.5,
    fontWeight: '800',
    color: '#263238',
  },
  ticketPts: {
    flexShrink: 0,
    fontSize: 9,
    fontWeight: '800',
    color: '#E65100',
  },
  ingRow: {
    flexDirection: 'row',
    flexWrap: 'wrap',
    gap: 2.5,
    marginTop: 3,
    marginBottom: 4,
  },
  pill: {
    borderRadius: 3,
    paddingHorizontal: 3,
    paddingVertical: 1,
  },
  pillText: {
    color: '#FFFFFF',
    fontSize: 7.5,
    fontWeight: '800',
  },
  timerTrack: {
    height: 4,
    backgroundColor: '#E0E0E0',
    borderRadius: 2,
    overflow: 'hidden',
  },
  timerFill: {
    height: 4,
    borderRadius: 2,
  },
  statsBox: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 10,
  },
  statItem: {
    alignItems: 'center',
  },
  statLabel: {
    fontSize: 8,
    color: '#90A4AE',
    fontWeight: '700',
  },
  statVal: {
    fontSize: 13,
    color: '#ECEFF1',
    fontWeight: '800',
  },
  scoreVal: {
    fontSize: 15,
    color: '#FFD54F',
    fontWeight: '900',
  },
  clockPill: {
    backgroundColor: '#2E3440',
    borderRadius: 8,
    paddingHorizontal: 10,
    paddingVertical: 6,
  },
  clockUrgent: {
    backgroundColor: '#C62828',
  },
  clockText: {
    color: '#FFFFFF',
    fontSize: 15,
    fontWeight: '900',
    fontVariant: ['tabular-nums'],
  },
});
