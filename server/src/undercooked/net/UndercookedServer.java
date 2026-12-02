package undercooked.net;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.List;
import undercooked.concurrency.BinarySemaphore;
import undercooked.game.RoomRegistry;

/** This server listens for TCP connections and starts a handler thread for each accepted socket. */
public class UndercookedServer {

    private final int requestedPort;
    private final RoomRegistry roomRegistry = new RoomRegistry();

    // The accept loop assigns each player a unique identifier before starting the handler.
    private int nextClientId = 1;

    private final BinarySemaphore clientsMutex = new BinarySemaphore(true);
    private final List<ClientConnection> activeClients = new ArrayList<>();

    private ServerSocket welcomeSocket;
    private volatile boolean running = false;
    private volatile Thread roomReaper;

    public UndercookedServer(int port) {
        this.requestedPort = port;
    }

    public void bind() throws IOException {
        this.welcomeSocket = new ServerSocket(requestedPort);
    }

    public int getBoundPort() {
        return welcomeSocket != null ? welcomeSocket.getLocalPort() : requestedPort;
    }

    public void serveForever() throws IOException {
        if (welcomeSocket == null) {
            bind();
        }
        running = true;
        roomReaper = new Thread(this::reapRooms, "RoomReaper");
        roomReaper.start();
        System.out.println("Undercooked TCP Server listening on port " + getBoundPort()
                + " (plain Java ServerSocket, zero frameworks)");

        while (running) {
            try {
                Socket connectionSocket = welcomeSocket.accept();
                String playerId = "p" + nextClientId++;
                ClientConnection conn = new ClientConnection(playerId, connectionSocket);

                clientsMutex.P();
                try {
                    activeClients.add(conn);
                } finally {
                    clientsMutex.V();
                }

                ClientHandlerThread handler = new ClientHandlerThread(conn, this);
                handler.start();
            } catch (SocketException se) {
                if (!running) {
                    break; // The server is shutting down.
                }
                System.err.println("Accept socket error: " + se.getMessage());
            } catch (IOException ioe) {
                if (running) {
                    System.err.println("Client accept I/O error: " + ioe.getMessage());
                }
            }
        }
    }

    private void reapRooms() {
        try {
            while (running) {
                Thread.sleep(1000L);
                roomRegistry.reapExpiredRooms(System.currentTimeMillis());
            }
        } catch (InterruptedException ignored) {
            // Server shutdown stops the reaper and then closes the registry.
        }
    }

    public void stop() {
        running = false;
        if (roomReaper != null) {
            roomReaper.interrupt();
        }
        if (welcomeSocket != null && !welcomeSocket.isClosed()) {
            try {
                welcomeSocket.close();
            } catch (IOException ignored) {
            }
        }
        List<ClientConnection> copy;
        clientsMutex.P();
        try {
            copy = new ArrayList<>(activeClients);
            activeClients.clear();
        } finally {
            clientsMutex.V();
        }
        for (ClientConnection c : copy) {
            c.close();
        }
        roomRegistry.shutdownAll();
    }

    public void onClientDisconnected(ClientConnection conn) {
        clientsMutex.P();
        try {
            activeClients.remove(conn);
        } finally {
            clientsMutex.V();
        }
    }

    public int getActiveClientCount() {
        clientsMutex.P();
        try {
            return activeClients.size();
        } finally {
            clientsMutex.V();
        }
    }

    public RoomRegistry getRoomRegistry() {
        return roomRegistry;
    }
}
