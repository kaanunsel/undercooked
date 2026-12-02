import React from 'react';
import { StyleSheet, Text, View } from 'react-native';
import type { ItemDto, StationItemDto, StationStaticDto } from '../types/protocol';

interface StationInfoProps {
  station: StationStaticDto;
  item?: StationItemDto;
  held: ItemDto | null;
  cleanPlates: number;
}

function describeStation(
  station: StationStaticDto,
  stationItem: StationItemDto | undefined,
  held: ItemDto | null,
  cleanPlates: number,
): { title: string; hint: string; accent: string } {
  switch (station.type) {
    case 'CRATE_BUN':
      return { title: 'Bun Crate', hint: 'Tap GRAB for Burger Bun', accent: '#FFB74D' };
    case 'CRATE_MEAT':
      return { title: 'Meat Crate', hint: 'Tap GRAB for Raw Patty', accent: '#EF9A9A' };
    case 'CRATE_LETTUCE':
      return { title: 'Lettuce Crate', hint: 'Tap GRAB for Lettuce', accent: '#81C784' };
    case 'CRATE_TOMATO':
      return { title: 'Tomato Crate', hint: 'Tap GRAB for Tomato', accent: '#E57373' };
    case 'CRATE_CHEESE':
      return { title: 'Cheese Crate', hint: 'Tap GRAB for Cheese', accent: '#FFF176' };
    case 'CHOPPING_BOARD':
      if (stationItem) {
        const isRaw =
          stationItem.item.type === 'RAW_LETTUCE' ||
          stationItem.item.type === 'RAW_TOMATO' ||
          stationItem.item.type === 'RAW_CHEESE';
        return {
          title: 'Chopping Board',
          hint: isRaw ? 'Hold CHOP (2s) to slice!' : 'Ready! Tap GRAB to pick up',
          accent: '#4DD0E1',
        };
      }
      return { title: 'Chopping Board', hint: 'Drop veggie/cheese, then hold CHOP', accent: '#4DD0E1' };
    case 'STOVE':
      if (stationItem?.item.type === 'COOKED_PATTY') {
        return { title: 'Stove • COOKED!', hint: 'Tap GRAB before it burns!', accent: '#69F0AE' };
      }
      if (stationItem?.item.type === 'BURNT_PATTY') {
        return { title: 'Stove • BURNT', hint: 'Grab & dump in Trash Bin', accent: '#FF5252' };
      }
      if (stationItem?.item.type === 'RAW_PATTY') {
        return { title: 'Stove • Cooking...', hint: 'Wait until bar turns green', accent: '#FFAB40' };
      }
      return { title: 'Stove', hint: 'Drop Raw Patty here to cook (4s)', accent: '#FF8A65' };
    case 'PLATE_DISPENSER':
      return {
        title: `Clean Plates (${cleanPlates}/4)`,
        hint: cleanPlates > 0 ? 'Tap GRAB to take / plate food' : 'Wait for dishwasher (4s)',
        accent: '#E0F7FA',
      };
    case 'SERVING_WINDOW':
      if (held?.type === 'PLATE' && held.recipe) {
        return { title: 'SERVING WINDOW ▶', hint: 'Tap GRAB to SERVE dish now!', accent: '#69F0AE' };
      }
      return { title: 'SERVING WINDOW ▶', hint: 'Bring plated recipe here to score!', accent: '#FFD54F' };
    case 'TRASH_BIN':
      return { title: 'Trash Bin', hint: 'Tap GRAB to discard mistakes', accent: '#B0BEC5' };
    default:
      if (stationItem && held) {
        return { title: 'Prep Counter', hint: 'Tap GRAB to plate / combine', accent: '#FFCC80' };
      }
      return { title: 'Prep Counter', hint: 'Tap GRAB to drop or pick up', accent: '#FFCC80' };
  }
}

export function StationInfo({ station, item, held, cleanPlates }: StationInfoProps) {
  const { title, hint, accent } = describeStation(station, item, held, cleanPlates);
  return (
    <View pointerEvents="none" style={[styles.tooltipCard, { borderLeftColor: accent }]}>
      <Text style={[styles.tooltipTitle, { color: accent }]}>{title}</Text>
      <Text style={styles.tooltipHint}>{hint}</Text>
    </View>
  );
}

const styles = StyleSheet.create({
  tooltipCard: {
    width: '100%',
    backgroundColor: 'rgba(18, 22, 28, 0.94)',
    borderRadius: 8,
    borderLeftWidth: 3.5,
    paddingHorizontal: 8,
    paddingVertical: 5,
    shadowColor: '#000',
    shadowOpacity: 0.35,
    shadowRadius: 4,
  },
  tooltipTitle: {
    fontSize: 11,
    fontWeight: '900',
  },
  tooltipHint: {
    color: '#ECEFF1',
    fontSize: 9.5,
    fontWeight: '600',
    marginTop: 1,
  },
});
