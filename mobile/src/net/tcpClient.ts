import TcpSocket from 'react-native-tcp-socket';
import type { ClientMessage, ServerMessage } from '../types/protocol';

export const DEFAULT_SERVER_HOST = '35.198.138.6';

type MessageListener = (msg: ServerMessage) => void;
type StatusListener = (connected: boolean, error?: string) => void;

/**
 * This client sends one JSON message per line. It keeps leftover bytes until a full line
 * arrives.
 */
class UndercookedTcpClient {
  private socket: ReturnType<typeof TcpSocket.createConnection> | null = null;
  private rxBuffer = '';
  private messageListeners = new Set<MessageListener>();
  private statusListeners = new Set<StatusListener>();
  private isConnected = false;

  connect(host: string, port: number): void {
    this.disconnect();
    this.rxBuffer = '';

    const sock = TcpSocket.createConnection(
      { host: host.trim(), port },
      () => {
        if (this.socket === sock) {
          sock.setKeepAlive(true);
          this.isConnected = true;
          this.notifyStatus(true);
        }
      },
    );

    this.socket = sock;

    sock.on('data', (chunk: string | { toString(encoding?: string): string }) => {
      if (this.socket !== sock) {
        return;
      }
      const text = typeof chunk === 'string' ? chunk : chunk.toString('utf8');
      this.rxBuffer += text;

      const lines = this.rxBuffer.split('\n');
      // Save any unfinished line for the next read.
      this.rxBuffer = lines.pop() ?? '';

      for (const rawLine of lines) {
        if (this.socket !== sock) {
          return;
        }
        const trimmed = rawLine.trim();
        if (!trimmed) {
          continue;
        }
        try {
          const parsed = JSON.parse(trimmed) as ServerMessage;
          for (const listener of this.messageListeners) {
            listener(parsed);
          }
        } catch (err) {
          console.warn('[TcpClient] Failed to parse JSON line:', trimmed, err);
        }
      }
    });

    sock.on('error', (error: Error) => {
      if (this.socket === sock) {
        const wasConnected = this.isConnected;
        this.disconnect();
        this.notifyStatus(false, error?.message || (wasConnected ? 'Connection lost' : 'Unable to reach TCP server'));
      }
    });

    sock.on('close', () => {
      if (this.socket === sock) {
        this.disconnect();
        this.notifyStatus(false);
      }
    });
  }

  send(msg: ClientMessage): boolean {
    if (!this.socket || !this.isConnected) {
      return false;
    }
    try {
      this.socket.write(JSON.stringify(msg) + '\n', 'utf8');
      return true;
    } catch (err) {
      console.warn('[TcpClient] Write error:', err);
      return false;
    }
  }

  disconnect(): void {
    const socket = this.socket;
    this.socket = null;
    this.isConnected = false;
    socket?.destroy();
    this.rxBuffer = '';
  }

  onMessage(listener: MessageListener): () => void {
    this.messageListeners.add(listener);
    return () => this.messageListeners.delete(listener);
  }

  onStatus(listener: StatusListener): () => void {
    this.statusListeners.add(listener);
    return () => this.statusListeners.delete(listener);
  }

  private notifyStatus(connected: boolean, error?: string): void {
    for (const listener of this.statusListeners) {
      listener(connected, error);
    }
  }
}

export const tcpClient = new UndercookedTcpClient();
