package dev.apksim;

import java.io.FileDescriptor;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicInteger;

final class Rights {
  static final ConcurrentMap<Integer, Integer> channels = new ConcurrentHashMap<>();
  static final AtomicInteger seq = new AtomicInteger();

  private static final Object LOAD_LOCK = new Object();
  private static final Object RECEIVE_LOCK = new Object();
  private static final Object[] SEND_LOCKS = new Object[16];
  private static volatile String loadedPath;
  private static volatile int dynamicPipe = -1;

  static {
    for (int i = 0; i < SEND_LOCKS.length; i++) {
      SEND_LOCKS[i] = new Object();
    }
  }

  private Rights() {}

  static native int pass(int socket, int fd, int tag);

  static native int bindUnixDgram(String path);

  static native int connectUnixDgram(String path);

  static native void closeFd(int fd);

  static void setPipeFd(int fd) {
    dynamicPipe = fd;
  }

  static boolean hasChannel(int port) {
    return port >= 0 && channels.containsKey(port);
  }

  static void ensureLoaded() throws IOException {
    String prop = System.getProperty("apksim.experimental.androidWebView.rights");
    if (prop == null || prop.isEmpty()) {
      throw new IOException("missing apksim.experimental.androidWebView.rights");
    }
    if (prop.equals(loadedPath)) {
      return;
    }
    synchronized (LOAD_LOCK) {
      if (prop.equals(loadedPath)) {
        return;
      }
      if (loadedPath != null) {
        throw new IOException("apksim.experimental.androidWebView.rights changed after native library load");
      }
      Path path = Path.of(prop);
      if (!path.isAbsolute() || !Files.isRegularFile(path)) {
        throw new IOException("invalid apksim.experimental.androidWebView.rights path");
      }
      try {
        System.load(path.toString());
      } catch (UnsatisfiedLinkError e) {
        throw new IOException("failed to load apksim.experimental.androidWebView.rights", e);
      }
      loadedPath = prop;
    }
  }

  private static int nextTag() {
    int tag;
    do {
      tag = seq.incrementAndGet();
    } while (tag == 0);
    return tag;
  }

  static int send(int port, int fd) throws IOException {
    ensureLoaded();
    if (fd < 0) {
      throw new IOException("invalid descriptor: " + fd);
    }
    Integer socket = channels.get(port);
    if (socket == null || socket < 0) {
      throw new IOException("unregistered peer");
    }
    int sock = socket;
    int tag;
    int r;
    synchronized (SEND_LOCKS[sock & (SEND_LOCKS.length - 1)]) {
      tag = nextTag();
      r = pass(sock, fd, tag);
    }
    if (r < 0) {
      throw new IOException("sendmsg " + r);
    }
    return tag;
  }

  static int receive(int tag) throws IOException {
    ensureLoaded();
    int pipe = dynamicPipe;
    if (pipe < 0) {
      Integer propPipe = Integer.getInteger("apksim.experimental.androidWebView.pipe");
      if (propPipe == null || propPipe < 0) {
        throw new IOException("missing or invalid apksim.experimental.androidWebView.pipe");
      }
      pipe = propPipe;
    }
    int fd;
    synchronized (RECEIVE_LOCK) {
      fd = pass(pipe, -1, tag);
    }
    if (fd < 0) {
      throw new IOException("recvmsg " + fd);
    }
    FileDescriptor raw = Descriptors.owning(fd);
    try {
      return RemoteFds.send(raw, 0);
    } finally {
      Descriptors.close(raw);
    }
  }
}
