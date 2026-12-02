package undercooked;

import undercooked.game.ConcurrencyLogger;
import undercooked.net.UndercookedServer;

/**
 * This class starts the game server. The command accepts a port and an optional --log-
 * concurrency flag.
 */
public final class Main {

    public static void main(String[] args) throws Exception {
        int port = 6789;
        for (String arg : args) {
            if ("--log-concurrency".equals(arg)) {
                ConcurrencyLogger.setEnabled(true);
            } else {
                try {
                    port = Integer.parseInt(arg);
                } catch (NumberFormatException ignored) {
                    System.err.println("Ignoring unrecognized argument: " + arg);
                }
            }
        }

        UndercookedServer server = new UndercookedServer(port);
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("\nShutting down Undercooked TCP server...");
            server.stop();
        }, "ShutdownHook"));

        server.serveForever();
    }
}
