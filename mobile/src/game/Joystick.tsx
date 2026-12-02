import React, { memo, useRef } from 'react';
import { StyleSheet, View } from 'react-native';
import { Gesture, GestureDetector } from 'react-native-gesture-handler';
import Animated, { runOnJS, useAnimatedStyle, useSharedValue } from 'react-native-reanimated';

interface JoystickProps {
  onMove: (dx: number, dy: number, facingDeg?: number) => void;
}

const OUTER_RADIUS = 56;
const KNOB_RADIUS = 24;
const MAX_DIST = OUTER_RADIUS - KNOB_RADIUS + 4;
const AIM_DEAD_ZONE = 0.10;
const MOVE_DEAD_ZONE = 0.38;
const SEND_INTERVAL_MS = 50; // Limit movement updates to twenty per second.

export const Joystick = memo(function GameJoystick({ onMove }: JoystickProps) {
  const knobX = useSharedValue(0);
  const knobY = useSharedValue(0);
  const lastSentRef = useRef(0);

  const emitMove = (nx: number, ny: number, released = false) => {
    const now = Date.now();
    if (!released && now - lastSentRef.current < SEND_INTERVAL_MS) {
      return;
    }
    lastSentRef.current = now;
    const distance = Math.hypot(nx, ny);
    const facingDeg = distance > AIM_DEAD_ZONE ? Math.atan2(ny, nx) * 180 / Math.PI : undefined;
    const moving = !released && distance > MOVE_DEAD_ZONE;
    onMove(moving ? nx : 0, moving ? ny : 0, facingDeg);
  };

  const pan = Gesture.Pan()
    .minDistance(2)
    .onUpdate((e) => {
      const dist = Math.hypot(e.translationX, e.translationY);
      const clamped = Math.min(dist, MAX_DIST);
      const angle = Math.atan2(e.translationY, e.translationX);
      const cx = dist > 0.01 ? Math.cos(angle) * clamped : 0;
      const cy = dist > 0.01 ? Math.sin(angle) * clamped : 0;
      knobX.value = cx;
      knobY.value = cy;
      runOnJS(emitMove)(cx / MAX_DIST, cy / MAX_DIST, false);
    })
    .onFinalize((e) => {
      runOnJS(emitMove)(e.translationX / MAX_DIST, e.translationY / MAX_DIST, true);
      knobX.value = 0;
      knobY.value = 0;
    });

  const knobStyle = useAnimatedStyle(() => ({
    transform: [{ translateX: knobX.value }, { translateY: knobY.value }],
  }));

  return (
    <GestureDetector gesture={pan}>
      <View style={styles.outer}>
        <Animated.View style={[styles.knob, knobStyle]} />
      </View>
    </GestureDetector>
  );
});

const styles = StyleSheet.create({
  outer: {
    width: OUTER_RADIUS * 2,
    height: OUTER_RADIUS * 2,
    borderRadius: OUTER_RADIUS,
    backgroundColor: 'rgba(255, 255, 255, 0.14)',
    borderWidth: 2,
    borderColor: 'rgba(255, 255, 255, 0.35)',
    alignItems: 'center',
    justifyContent: 'center',
  },
  knob: {
    width: KNOB_RADIUS * 2,
    height: KNOB_RADIUS * 2,
    borderRadius: KNOB_RADIUS,
    backgroundColor: 'rgba(255, 193, 7, 0.9)',
    borderWidth: 2,
    borderColor: '#FFF8E1',
  },
});
