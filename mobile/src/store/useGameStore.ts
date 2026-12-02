import { create } from 'zustand';
import { DEFAULT_SERVER_HOST, tcpClient } from '../net/tcpClient';
import { playGameSound } from '../game/soundManager';
import type {
  ConcurrencyEventDto,
  LobbyPlayerDto,
  OrderDto,
  PlayerSnapshotDto,
  ShiftResultDto,
  RoomState,
  RoomSummaryDto,
  ServerMessage,
  StationItemDto,
  StationStaticDto,
} from '../types/protocol';

export interface ToastNotice {
  id: number;
  text: string;
  tone: 'info' | 'good' | 'bad';
}

interface GameStore {
  serverHost: string;
  serverPort: number;
  playerName: string;
  connected: boolean;
  connecting: boolean;
  resuming: boolean;
  connectionError: string | null;
  playerId: string | null;

  openRooms: RoomSummaryDto[];
  roomCode: string | null;
  hostId: string | null;
  roomState: RoomState | null;
  durationSec: number;
  lobbyPlayers: LobbyPlayerDto[];

  gridW: number;
  gridH: number;
  stations: StationStaticDto[];
  lastSeq: number;
  timeLeftMs: number;
  score: number;
  cleanPlates: number;
  washingPlates: number;
  players: PlayerSnapshotDto[];
  stationItems: StationItemDto[];
  orders: OrderDto[];
  toast: ToastNotice | null;
  concurrencyNotice: ConcurrencyEventDto | null;
  concurrencyDetail: ConcurrencyEventDto | null;
  openConcurrencyDetails: (notice: ConcurrencyEventDto) => void;
  closeConcurrencyDetails: () => void;

  gameOver: ShiftResultDto | null;

  setServerConfig: (host: string, port: number, name: string) => void;
  connectToServer: () => void;
  disconnectFromServer: () => void;
  setAppActive: (active: boolean) => void;
  refreshRooms: () => void;
  createRoom: (durationSec: number) => void;
  joinRoom: (code: string) => void;
  toggleReady: () => void;
  startGame: () => void;
  returnToLobby: () => void;
  leaveRoom: () => void;
  sendMove: (dx: number, dy: number, facingDeg?: number) => void;
  sendInteract: () => void;
  sendChop: (active: boolean) => void;
  clearError: () => void;
}

let toastCounter = 1;
const PING_INTERVAL_MS = 3000;
const PING_TIMEOUT_MS = 7000;
const RESUME_RETRY_MS = 2000;

const emptyRoom = {
  roomCode: null,
  hostId: null,
  roomState: null,
  lobbyPlayers: [],
  players: [],
  orders: [],
  gameOver: null,
  toast: null,
  concurrencyNotice: null,
  lastSeq: 0,
};

export const useGameStore = create<GameStore>((set, get) => {
  let session: { roomCode: string; token: string } | null = null;
  let transportConnected = false;
  let appActive = true;
  let pingId = 0;
  let pendingPing: { id: number; at: number } | undefined;
  let rttMs: number | undefined;
  let pingTimer: ReturnType<typeof setInterval> | undefined;
  let retryTimer: ReturnType<typeof setTimeout> | undefined;

  const stopPings = () => {
    clearInterval(pingTimer);
    pendingPing = undefined;
    rttMs = undefined;
  };

  const connectTransport = () => {
    const { serverHost, serverPort } = get();
    tcpClient.connect(serverHost, serverPort);
  };

  const retryRoom = () => {
    clearTimeout(retryTimer);
    if (appActive && session) {
      retryTimer = setTimeout(() => {
        if (transportConnected) {
          resumeRoom();
        } else {
          connectTransport();
          retryRoom();
        }
      }, RESUME_RETRY_MS);
    }
  };

  const resumeRoom = () => {
    if (session) {
      set({ resuming: true });
      tcpClient.send({ type: 'RESUME_ROOM', ...session });
      retryRoom();
    }
  };

  const onTransportLost = (error?: string) => {
    transportConnected = false;
    stopPings();
    if (session) {
      set({ resuming: true });
      retryRoom();
    } else {
      set({ ...emptyRoom, connected: false, connecting: false, connectionError: error ?? null });
    }
  };

  const startPings = () => {
    stopPings();
    const ping = () => {
      if (pendingPing) {
        if (session && Date.now() - pendingPing.at >= PING_TIMEOUT_MS) {
          tcpClient.disconnect();
          onTransportLost();
        }
        return;
      }
      const id = ++pingId;
      if (tcpClient.send({ type: 'PING', id, rttMs })) {
        pendingPing = { id, at: Date.now() };
      }
    };
    ping();
    pingTimer = setInterval(ping, PING_INTERVAL_MS);
  };

  tcpClient.onStatus((connected, error) => {
    if (!connected) {
      onTransportLost(error);
      return;
    }
    transportConnected = true;
    set({ connected: true, connecting: false, connectionError: null });
    if (session) {
      if (appActive) {
        resumeRoom();
      }
    } else {
      tcpClient.send({ type: 'HELLO', name: get().playerName });
      tcpClient.send({ type: 'LIST_ROOMS' });
    }
    if (appActive) {
      startPings();
    }
  });

  tcpClient.onMessage((msg: ServerMessage) => {
    switch (msg.type) {
      case 'WELCOME':
        if (!session) {
          set({ playerId: msg.playerId, connectionError: null });
        }
        break;

      case 'PONG':
        if (pendingPing && msg.id === pendingPing.id) {
          rttMs = Math.max(0, Date.now() - pendingPing.at);
          pendingPing = undefined;
        } else if (msg.id === undefined) {
          pendingPing = undefined;
        }
        break;

      case 'ROOM_SESSION':
        session = { roomCode: msg.roomCode, token: msg.token };
        set({ playerId: msg.playerId });
        if (!appActive) {
          tcpClient.send({ type: 'SUSPEND_ROOM' });
        }
        break;

      case 'ROOM_SYNC': {
        if (session?.roomCode !== msg.roomCode) {
          return;
        }
        clearTimeout(retryTimer);
        set({
          roomCode: msg.roomCode,
          playerId: msg.playerId,
          hostId: msg.hostId,
          durationSec: msg.durationSec,
          roomState: msg.state,
          lobbyPlayers: msg.players,
          lastSeq: msg.seq,
          resuming: false,
          connectionError: null,
          gameOver: msg.state === 'FINISHED' ? msg.result : null,
          ...(msg.state === 'PLAYING' && {
            gridW: msg.gridW,
            gridH: msg.gridH,
            stations: msg.stations,
            ...msg.snapshot,
          }),
        });
        break;
      }

      case 'CONCURRENCY_EVENT':
        if (msg.actorId === get().playerId || msg.peerId === get().playerId) {
          set({ concurrencyNotice: msg });
          setTimeout(() => {
            if (get().concurrencyNotice === msg) {
              set({ concurrencyNotice: null });
            }
          }, 6000);
        }
        break;

      case 'ROOM_LIST':
        set({ openRooms: msg.rooms });
        break;

      case 'LOBBY_STATE':
        set({
          roomCode: msg.roomCode,
          hostId: msg.hostId,
          roomState: msg.state,
          durationSec: msg.durationSec,
          lobbyPlayers: msg.players,
          gameOver: null,
          connectionError: null,
        });
        break;

      case 'GAME_START':
        set({
          roomCode: msg.roomCode,
          roomState: 'PLAYING',
          gridW: msg.gridW,
          gridH: msg.gridH,
          durationSec: msg.durationSec,
          stations: msg.stations,
          lastSeq: msg.seq,
          timeLeftMs: msg.durationSec * 1000,
          score: 0,
          cleanPlates: 4,
          washingPlates: 0,
          stationItems: [],
          orders: [],
          concurrencyNotice: null,
          gameOver: null,
        });
        playGameSound('NEW_ORDER');
        break;

      case 'STATE_SNAPSHOT': {
        // Ignore snapshots with an older sequence number.
        if (msg.seq < get().lastSeq) {
          return;
        }
        set({
          lastSeq: msg.seq,
          hostId: msg.hostId ?? get().hostId,
          timeLeftMs: msg.timeLeftMs,
          score: msg.score,
          cleanPlates: msg.cleanPlates,
          washingPlates: msg.washingPlates,
          players: msg.players,
          stationItems: msg.stationItems,
          orders: msg.orders,
        });
        break;
      }

      case 'GAME_EVENT': {
        playGameSound(msg.event);
        let tone: ToastNotice['tone'] = 'info';
        let text = '';
        if (msg.event === 'ORDER_COMPLETE') {
          tone = 'good';
          text = `${msg.detail} (+${msg.pointsDelta} pts)`;
        } else if (msg.event === 'WRONG_DISH' || msg.event === 'ORDER_EXPIRED') {
          tone = 'bad';
          text = `${msg.detail} (${msg.pointsDelta} pts)`;
        } else if (msg.event === 'PATTY_BURNT') {
          tone = 'bad';
          text = 'Patty burnt on stove!';
        } else if (msg.event === 'TOAST' || msg.event === 'PLATE_RETURNED') {
          tone = msg.event === 'PLATE_RETURNED' ? 'good' : 'info';
          text = msg.detail;
        }
        if (text) {
          const id = toastCounter++;
          set({ toast: { id, text, tone } });
          setTimeout(() => {
            if (get().toast?.id === id) {
              set({ toast: null });
            }
          }, 2400);
        }
        break;
      }

      case 'GAME_OVER':
        playGameSound('ORDER_COMPLETE');
        set({
          roomState: 'FINISHED',
          score: msg.score,
          gameOver: {
            score: msg.score,
            stars: msg.stars,
            ordersCompleted: msg.ordersCompleted,
            ordersExpired: msg.ordersExpired,
            playerStats: msg.playerStats,
          },
        });
        break;

      case 'LEFT_ROOM':
        session = null;
        clearTimeout(retryTimer);
        set({ ...emptyRoom, resuming: false });
        tcpClient.send({ type: 'LIST_ROOMS' });
        break;

      case 'ERROR':
        if (msg.code === 'RESUME_FAILED') {
          session = null;
          clearTimeout(retryTimer);
          set({ ...emptyRoom, resuming: false, connectionError: msg.message });
          tcpClient.send({ type: 'LIST_ROOMS' });
        } else if (msg.code !== 'SYNC_BUSY') {
          set({ connectionError: msg.message });
        }
        break;
    }
  });

  return {
    serverHost: DEFAULT_SERVER_HOST,
    serverPort: 6789,
    playerName: '',
    connected: false,
    connecting: false,
    resuming: false,
    connectionError: null,
    playerId: null,

    openRooms: [],
    roomCode: null,
    hostId: null,
    roomState: null,
    durationSec: 180,
    lobbyPlayers: [],

    gridW: 12,
    gridH: 8,
    stations: [],
    lastSeq: 0,
    timeLeftMs: 180_000,
    score: 0,
    cleanPlates: 4,
    washingPlates: 0,
    players: [],
    stationItems: [],
    orders: [],
    toast: null,
    concurrencyNotice: null,
    concurrencyDetail: null,
    gameOver: null,

    setServerConfig: (host, port, name) =>
      set({ serverHost: host, serverPort: port, playerName: name }),

    connectToServer: () => {
      if (!get().playerName.trim()) {
        set({ connectionError: 'Enter a chef nickname.' });
        return;
      }
      set({ connecting: true, connectionError: null });
      connectTransport();
    },

    disconnectFromServer: () => {
      session = null;
      transportConnected = false;
      clearTimeout(retryTimer);
      stopPings();
      tcpClient.disconnect();
      set({ ...emptyRoom, connected: false, connecting: false, resuming: false });
    },

    setAppActive: (nextActive) => {
      if (appActive === nextActive) {
        return;
      }
      appActive = nextActive;
      if (!appActive) {
        clearTimeout(retryTimer);
        stopPings();
        if (session) {
          tcpClient.send({ type: 'SUSPEND_ROOM' });
        }
      } else if (transportConnected) {
        resumeRoom();
        startPings();
      } else if (session) {
        connectTransport();
        retryRoom();
      }
    },

    refreshRooms: () => {
      tcpClient.send({ type: 'LIST_ROOMS' });
    },

    createRoom: (durationSec) => {
      tcpClient.send({ type: 'CREATE_ROOM', durationSec });
    },

    joinRoom: (code) => {
      tcpClient.send({ type: 'JOIN_ROOM', roomCode: code.trim().toUpperCase() });
    },

    toggleReady: () => {
      const { lobbyPlayers, playerId } = get();
      const me = lobbyPlayers.find((p) => p.id === playerId);
      tcpClient.send({ type: 'SET_READY', ready: !(me?.ready ?? false) });
    },

    startGame: () => {
      tcpClient.send({ type: 'START_GAME' });
    },

    returnToLobby: () => {
      tcpClient.send({ type: 'RETURN_LOBBY' });
    },

    leaveRoom: () => {
      if (!tcpClient.send({ type: 'LEAVE_ROOM' })) {
        get().disconnectFromServer();
      }
    },

    sendMove: (dx, dy, facingDeg) => {
      if (!get().resuming) {
        tcpClient.send({ type: 'MOVE', dx, dy, facingDeg });
      }
    },

    sendInteract: () => {
      tcpClient.send({ type: 'INTERACT' });
    },

    sendChop: (active) => {
      tcpClient.send({ type: 'CHOP', active });
    },

    openConcurrencyDetails: (notice) => set({ concurrencyDetail: notice }),
    closeConcurrencyDetails: () => set({ concurrencyDetail: null }),
    clearError: () => set({ connectionError: null }),
  };
});
