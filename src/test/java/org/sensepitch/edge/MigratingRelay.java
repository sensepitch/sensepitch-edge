package org.sensepitch.edge;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.List;

/// A UDP relay between a QUIC client and the edge that simulates a NAT rebinding: after
/// [#migrate()] it sends the client's packets to the edge from a socket on another loopback
/// address, [#MIGRATED_ADDRESS], and passes the edge's answers to both sockets back. For
/// [QuicListenerIT]; Linux routes all of `127.0.0.0/8` to the loopback interface.
///
/// @author Jens Wilke
final class MigratingRelay implements AutoCloseable {

  /// The client address the edge sees after the migration
  static final String MIGRATED_ADDRESS = "127.0.0.2";

  /// The largest UDP payload, RFC 9000 section 14 allows up to 65527 bytes for QUIC
  private static final int MAX_DATAGRAM = 65_527;

  private final InetSocketAddress edge;
  private final DatagramSocket clientSide;
  private final List<DatagramSocket> sockets = new ArrayList<>();
  private final List<Thread> threads = new ArrayList<>();
  private volatile DatagramSocket edgeSide;
  private volatile SocketAddress client;

  MigratingRelay(InetSocketAddress edge) throws IOException {
    this.edge = edge;
    clientSide = open(Loopback.ADDRESS);
    edgeSide = open(Loopback.ADDRESS);
    start(
        "relay-from-client",
        () -> {
          DatagramPacket packet = packet();
          clientSide.receive(packet);
          client = packet.getSocketAddress();
          edgeSide.send(new DatagramPacket(packet.getData(), packet.getLength(), this.edge));
        });
    passAnswersFrom(edgeSide);
  }

  /// The address the client connects to
  InetSocketAddress address() {
    return (InetSocketAddress) clientSide.getLocalSocketAddress();
  }

  /// Sends the next packets of the client from [#MIGRATED_ADDRESS]
  void migrate() throws IOException {
    DatagramSocket migrated = open(MIGRATED_ADDRESS);
    passAnswersFrom(migrated);
    edgeSide = migrated;
  }

  /// The port the edge sees after [#migrate()]
  int migratedPort() {
    return edgeSide.getLocalPort();
  }

  private void passAnswersFrom(DatagramSocket socket) {
    start(
        "relay-to-client",
        () -> {
          DatagramPacket packet = packet();
          socket.receive(packet);
          clientSide.send(new DatagramPacket(packet.getData(), packet.getLength(), client));
        });
  }

  private DatagramSocket open(String address) throws IOException {
    DatagramSocket socket = new DatagramSocket(0, InetAddress.getByName(address));
    sockets.add(socket);
    return socket;
  }

  private static DatagramPacket packet() {
    return new DatagramPacket(new byte[MAX_DATAGRAM], MAX_DATAGRAM);
  }

  /// Runs `step` until its socket is closed
  private void start(String name, Step step) {
    Thread thread =
        new Thread(
            () -> {
              try {
                while (true) {
                  step.run();
                }
              } catch (SocketException closed) {
                // close() ends the relay
              } catch (IOException e) {
                throw new IllegalStateException(e);
              }
            },
            name);
    thread.setDaemon(true);
    thread.start();
    threads.add(thread);
  }

  @Override
  public void close() throws InterruptedException {
    sockets.forEach(DatagramSocket::close);
    for (Thread thread : threads) {
      thread.join();
    }
  }

  private interface Step {
    void run() throws IOException;
  }
}
