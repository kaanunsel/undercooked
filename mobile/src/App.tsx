import React, { useEffect } from 'react';
import { AppState, LogBox, StatusBar, StyleSheet } from 'react-native';
import { GestureHandlerRootView } from 'react-native-gesture-handler';
import { SafeAreaProvider } from 'react-native-safe-area-context';
import { NavigationContainer } from '@react-navigation/native';
import { createNativeStackNavigator } from '@react-navigation/native-stack';
import { useGameStore } from './store/useGameStore';
import { ConnectScreen } from './screens/ConnectScreen';
import { LobbyScreen } from './screens/LobbyScreen';
import { GameScreen } from './screens/GameScreen';
import { ResultsScreen } from './screens/ResultsScreen';
import { ConcurrencyDetails } from './game/ConcurrencyDetails';

LogBox.ignoreAllLogs(true);

const Stack = createNativeStackNavigator();

export default function App() {
  const connected = useGameStore((s) => s.connected);
  const roomState = useGameStore((s) => s.roomState);
  const setAppActive = useGameStore((s) => s.setAppActive);

  useEffect(() => {
    setAppActive(AppState.currentState == null || AppState.currentState === 'active');
    const subscription = AppState.addEventListener('change', (state) => setAppActive(state === 'active'));
    return () => subscription.remove();
  }, [setAppActive]);

  return (
    <GestureHandlerRootView style={styles.root}>
      <SafeAreaProvider>
        <StatusBar hidden />
        <NavigationContainer>
          <Stack.Navigator screenOptions={{ headerShown: false, animation: 'fade' }}>
            {!connected ? (
              <Stack.Screen name="Connect" component={ConnectScreen} />
            ) : roomState === 'PLAYING' ? (
              <Stack.Screen name="Game" component={GameScreen} />
            ) : roomState === 'FINISHED' ? (
              <Stack.Screen name="Results" component={ResultsScreen} />
            ) : (
              <Stack.Screen name="Lobby" component={LobbyScreen} />
            )}
          </Stack.Navigator>
        </NavigationContainer>
        <ConcurrencyDetails />
      </SafeAreaProvider>
    </GestureHandlerRootView>
  );
}

const styles = StyleSheet.create({
  root: {
    flex: 1,
    backgroundColor: '#161920',
  },
});
