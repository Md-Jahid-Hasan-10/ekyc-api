package com.ekyc.api.common;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * A TCP server that accepts connections and never answers.
 *
 * <p><strong>THIS IS THE CONDITION THE 10.6 SCAN ACTUALLY MEASURED, AND IT IS NOT THE
 * SAME AS "REDIS IS NOT THERE".</strong>
 *
 * <p>The scan stopped the redis container and recorded this:
 *
 * <pre>
 *   "API key cache read failed; falling back to the database:
 *    Redis command timed out"
 * </pre>
 *
 * <p>A <strong>command</strong> timeout means the connection was ESTABLISHED and the server
 * then never replied. A refused connection is a different condition: it fails in
 * milliseconds, the connect timeout is never reached, and the command timeout — which is
 * the thing the fix changes — never applies. An integration test that pointed the API at
 * a dead port would therefore have stayed green with the 60-second command timeout
 * restored. That is the D140 shape: the test could not tell the two conditions apart.
 *
 * <p>So the black hole accepts the connection, reads the request, and says nothing. The
 * connect succeeds, exactly as it did in the scan, and the command timeout is what has
 * to save the request.
 *
 * <p><strong>IT IS A SOCKET, NOT A BEAN, AND THAT IS WHY IT IS NOT A
 * {@code @Configuration}.</strong> A nested {@code @Configuration} inside a test class is
 * auto-detected by {@code @SpringBootTest} as a candidate <em>primary</em> configuration
 * class. It then REPLACES {@code EkycApiApplication} rather than joining it, and the
 * context fails to start with {@code MissingWebServerFactoryBeanException} — no servlet
 * container, because the application's own configuration is no longer in play. The
 * measured log said it plainly: {@code classes =
 * [com.ekyc.api.gateway.RedisOutageIT.BlackHoleConfiguration]}.
 *
 * <p>It lives here, in {@code com.ekyc.api.common}, so that the outage tests which need
 * it can each start their own on their own port, and so that the class is not duplicated
 * across them.
 */
public final class BlackHoleRedis implements AutoCloseable {

    /**
     * The port the black hole listens on.
     */
    private final int port;

    /**
     * The listening socket.
     */
    private final ServerSocket serverSocket;

    /**
     * The thread that accepts connections.
     */
    private final Thread acceptor;

    /**
     * Starts a black hole on the given port.
     *
     * @param port the port to listen on
     * @throws IOException if the port cannot be bound
     */
    public BlackHoleRedis(int port) throws IOException {
        this.port = port;
        this.serverSocket = new ServerSocket();
        this.serverSocket.setReuseAddress(true);
        this.serverSocket.bind(new InetSocketAddress("127.0.0.1", port));

        this.acceptor = new Thread(() -> {
            while (!serverSocket.isClosed()) {
                try {
                    Socket connection = serverSocket.accept();
                    // Read whatever arrives, and never write anything back. The
                    // connection is deliberately NOT closed: a closed connection would
                    // fail fast, and a fast failure is the condition this is NOT about.
                    connection.setSoTimeout(0);
                    new Thread(() -> {
                        try {
                            byte[] buffer = new byte[4096];
                            while (connection.getInputStream().read(buffer) >= 0) {
                                // Keep reading. Keep the socket open. Say nothing.
                            }
                        } catch (IOException ignored) {
                            // The socket was closed on shutdown. Nothing to do.
                        }
                    }).start();
                } catch (IOException exception) {
                    if (serverSocket.isClosed()) {
                        return;
                    }
                }
            }
        }, "black-hole-redis-" + port);
        this.acceptor.setDaemon(true);
    }

    /**
     * The port this black hole is listening on.
     *
     * @return the port
     */
    public int port() {
        return port;
    }

    /**
     * Starts accepting connections.
     */
    public void start() {
        acceptor.start();
    }

    /**
     * Stops listening.
     *
     * <p>Without this the JVM would not exit — the accept loop is a daemon thread, but
     * the {@link ServerSocket} itself is a real file descriptor that has to be closed.
     *
     * @throws IOException if the socket cannot be closed
     */
    @Override
    public void close() throws IOException {
        serverSocket.close();
    }
}
