import React from 'react';
import { Modal, Pressable, ScrollView, StyleSheet, Text, View } from 'react-native';
import { useSafeAreaInsets } from 'react-native-safe-area-context';
import { useGameStore } from '../store/useGameStore';
import type { ConcurrencyEventDto } from '../types/protocol';

export const CONCURRENCY_TITLES: Record<ConcurrencyEventDto['event'], string> = {
  CHOP_CONTENTION: 'Chopping board busy',
  CHOP_HANDOFF: 'Chopping handoff',
  STATION_LOCK_WAIT: 'Station lock wait',
  PLATE_POOL_EMPTY: 'All plates in use',
  ORDER_TRANSACTION: 'Order transaction',
};

export function ConcurrencyDetails() {
  const event = useGameStore((s) => s.concurrencyDetail);
  const close = useGameStore((s) => s.closeConcurrencyDetails);
  const insets = useSafeAreaInsets();

  if (!event) {
    return null;
  }

  return (
    <Modal transparent animationType="fade" supportedOrientations={['landscape']} onRequestClose={() => {}}>
      <View style={[styles.scrim, { paddingHorizontal: Math.max(24, insets.left, insets.right) }]}>
        <View style={styles.card} accessibilityViewIsModal>
          <View style={styles.header}>
            <Text accessibilityRole="header" style={styles.title}>{CONCURRENCY_TITLES[event.event]}</Text>
            <Pressable accessibilityRole="button" accessibilityLabel="Close concurrency details" onPress={close} style={styles.close}>
              <Text style={styles.closeText}>✕</Text>
            </Pressable>
          </View>
          <ScrollView style={styles.body}>
            <Text style={styles.detail}>{event.detail}</Text>
            <Text style={styles.meta}>
              {event.station.replaceAll('_', ' ')} #{event.stationId} · ({event.tileX}, {event.tileY})
            </Text>
            <Text style={styles.meta}>
              {event.actorName} · Event #{event.seq} · {new Date(event.atMs).toLocaleTimeString()}
            </Text>
          </ScrollView>
        </View>
      </View>
    </Modal>
  );
}

const styles = StyleSheet.create({
  scrim: {
    flex: 1,
    backgroundColor: 'rgba(0, 0, 0, 0.66)',
    alignItems: 'center',
    justifyContent: 'center',
  },
  card: {
    width: '100%',
    maxWidth: 420,
    maxHeight: '85%',
    borderRadius: 14,
    backgroundColor: '#212630',
    borderWidth: 1,
    borderColor: '#4B5563',
    padding: 16,
  },
  header: {
    flexDirection: 'row',
    alignItems: 'center',
    gap: 8,
  },
  title: {
    flex: 1,
    color: '#FFD54F',
    fontSize: 18,
    fontWeight: '800',
  },
  body: {
    flexGrow: 0,
  },
  detail: {
    color: '#FFFFFF',
    marginTop: 12,
    marginBottom: 8,
    fontSize: 14,
    lineHeight: 20,
  },
  meta: {
    color: '#B0BEC5',
    fontSize: 11,
    lineHeight: 17,
  },
  close: {
    width: 36,
    height: 36,
    borderRadius: 18,
    alignItems: 'center',
    justifyContent: 'center',
    backgroundColor: '#333C49',
  },
  closeText: {
    color: '#FFFFFF',
    fontSize: 16,
  },
});
