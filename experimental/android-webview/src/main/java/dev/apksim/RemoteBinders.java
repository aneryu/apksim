package dev.apksim;

import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.RemoteException;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.ObjectInputFilter;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Cross-process Binder transport for the offline Android WebView experiment.
 *
 * <p>Extends loopback Binder framing with wire-ordered {@link Rights} ({@code SCM_RIGHTS})
 * descriptor passing: encoding and TCP frame transmission run under {@code synchronized (os)} so
 * descriptor tags enter the Unix datagram socket in exact TCP frame order, and incoming frames
 * decode their descriptor tags on the single connection reader thread before dispatching
 * {@code transact} onto the binder thread pool.
 */
final class RemoteBinders {
  private static final int TX = 1, REPLY = 2;
  private static final int OK = 0, FAILED = 1, NO_HANDLE = 2, EXCEPTION = 3;
  private static final int MAX_FRAME = 16 << 20;
  private static final long KEY = new SecureRandom().nextLong();
  private static final ObjectInputFilter VALUES =
      ObjectInputFilter.Config.createFilter(
          "maxdepth=20;maxrefs=100000;maxbytes="
              + MAX_FRAME
              + ";java.lang.*;java.util.*;java.math.*;java.time.*;!*");

  private static ServerSocket server;
  private static final Map<Integer, IBinder> exported = new ConcurrentHashMap<>();
  private static final Map<IBinder, Integer> handles = new IdentityHashMap<>();
  private static final AtomicInteger nextHandle = new AtomicInteger(1);
  private static final Map<Integer, Conn> out = new ConcurrentHashMap<>();
  private static final Map<Long, Proxy> proxies = new HashMap<>();
  private static final ExecutorService pool =
      Executors.newCachedThreadPool(
          r -> {
            Thread t = new Thread(r, "apksim-binder");
            t.setDaemon(true);
            return t;
          });

  private RemoteBinders() {}

  static synchronized int port() throws IOException {
    if (server == null) {
      server = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
      ServerSocket s = server;
      Thread t =
          new Thread(
              () -> {
                while (true) {
                  try {
                    Socket c = s.accept();
                    pool.execute(() -> admit(c));
                  } catch (IOException e) {
                    return;
                  }
                }
              },
              "apksim-binder-accept");
      t.setDaemon(true);
      t.start();
    }
    return server.getLocalPort();
  }

  static String endpoint() throws IOException {
    return port() + ":" + Long.toHexString(KEY);
  }

  private static void admit(Socket c) {
    try {
      c.setSoTimeout(5000);
      DataInputStream in = new DataInputStream(c.getInputStream());
      long key = in.readLong();
      if (!MessageDigest.isEqual(longBytes(key), longBytes(KEY))) {
        throw new IOException("wrong key");
      }
      Caller who = Caller.read(in);
      c.setSoTimeout(0);
      Conn conn = new Conn(c, -1, 0);
      conn.peer = who;
      conn.start();
    } catch (IOException e) {
      try {
        c.close();
      } catch (IOException ignored) {
      }
    }
  }

  private static byte[] longBytes(long v) {
    return ByteBuffer.allocate(8).putLong(v).array();
  }

  static int export(IBinder b) throws IOException {
    port();
    synchronized (handles) {
      Integer h = handles.get(b);
      if (h != null) {
        return h;
      }
      int n = nextHandle.getAndIncrement();
      handles.put(b, n);
      exported.put(n, b);
      return n;
    }
  }

  static IBinder get(String endpoint, int handle) throws IOException {
    int colon = endpoint.indexOf(':');
    if (colon < 0) {
      throw new IOException("not a binder endpoint: " + endpoint);
    }
    return get(
        Integer.parseInt(endpoint.substring(0, colon)),
        Long.parseUnsignedLong(endpoint.substring(colon + 1), 16),
        handle);
  }

  private static IBinder get(int port, long key, int handle) throws IOException {
    if (port == port() && key == KEY) {
      IBinder b = exported.get(handle);
      if (b != null) {
        return b;
      }
    }
    synchronized (proxies) {
      return proxies.computeIfAbsent(
          ((long) port << 32) | (handle & 0xffffffffL), k -> new Proxy(port, key, handle));
    }
  }

  private static Conn connect(int port, long key) throws IOException {
    Conn c = out.get(port);
    if (c != null && !c.closed) {
      return c;
    }
    synchronized (out) {
      c = out.get(port);
      if (c != null && !c.closed) {
        return c;
      }
      Socket s = new Socket(InetAddress.getLoopbackAddress(), port);
      c = new Conn(s, port, key);
      out.put(port, c);
      c.start();
      return c;
    }
  }

  private record EncodedPayload(byte[] bytes, boolean sentRights) {}

  private record PlacedBinder(int at, IBinder binder) {}

  private record PlacedFile(int at, int id) {}

  private static final class DecodedPayload {
    static final DecodedPayload EMPTY =
        new DecodedPayload(new byte[0], List.of(), List.of(), List.of(), null);

    final byte[] data;
    final List<PlacedBinder> binders;
    final List<PlacedFile> files;
    final List<Integer> transitIds;
    final Throwable error;
    private final AtomicBoolean released = new AtomicBoolean();

    DecodedPayload(
        byte[] data,
        List<PlacedBinder> binders,
        List<PlacedFile> files,
        List<Integer> transitIds,
        Throwable error) {
      this.data = data;
      this.binders = binders;
      this.files = files;
      this.transitIds = transitIds;
      this.error = error;
    }

    void fill(Parcel target) throws Exception {
      if (error != null) {
        throw error instanceof Exception ex
            ? ex
            : new IllegalStateException("cannot read a Parcel from another app: " + error, error);
      }
      if (!released.compareAndSet(false, true)) {
        throw new IllegalStateException("decoded payload already consumed");
      }
      boolean ok = false;
      int placedCount = 0;
      try {
        ParcelBuffer buf = ShadowSimParcel.buffer(target);
        buf.fill(data);
        for (PlacedBinder b : binders) {
          buf.placeBinder(b.at(), b.binder());
        }
        for (PlacedFile f : files) {
          buf.placeFile(f.at(), f.id());
          placedCount++;
        }
        ok = true;
      } finally {
        if (!ok) {
          for (int i = placedCount; i < files.size(); i++) {
            RemoteFds.sent(files.get(i).id());
          }
        }
      }
    }

    void discard() {
      if (released.compareAndSet(false, true)) {
        for (int id : transitIds) {
          RemoteFds.sent(id);
        }
      }
    }
  }

  private record ReplyFrame(int status, DecodedPayload payload) {}

  private static final class Conn {
    final Socket socket;
    final int port;
    final DataOutputStream os;
    final DataInputStream is;
    final Map<Integer, CompletableFuture<ReplyFrame>> waiting = new ConcurrentHashMap<>();
    final AtomicInteger nextTx = new AtomicInteger(1);
    final ExecutorService oneway =
        Executors.newSingleThreadExecutor(
            r -> {
              Thread t = new Thread(r, "apksim-binder-oneway");
              t.setDaemon(true);
              return t;
            });
    volatile boolean closed;
    volatile Caller peer;

    Conn(Socket s, int port, long key) throws IOException {
      this.socket = s;
      this.port = port;
      s.setTcpNoDelay(true);
      os = new DataOutputStream(new BufferedOutputStream(s.getOutputStream(), 1 << 16));
      is = new DataInputStream(new BufferedInputStream(s.getInputStream(), 1 << 16));
      if (port >= 0) {
        os.writeLong(key);
      }
      Caller.SELF.write(os);
      os.flush();
    }

    void start() {
      Thread t = new Thread(this::read, "apksim-binder-reader");
      t.setDaemon(true);
      t.start();
    }

    private void writeFrame(int type, int tx, int a, int b, int c, byte[] payload)
        throws IOException {
      os.writeByte(type);
      os.writeInt(tx);
      os.writeInt(a);
      os.writeInt(b);
      os.writeInt(c);
      os.writeInt(payload.length);
      os.write(payload);
      os.flush();
    }

    private void read() {
      try {
        if (peer == null) {
          peer = Caller.read(is);
        }
        while (true) {
          int type = is.readByte();
          int tx = is.readInt(), a = is.readInt(), b = is.readInt(), c = is.readInt();
          int length = is.readInt();
          if (length < 0 || length > MAX_FRAME) {
            throw new IOException("a frame of " + length + " bytes");
          }
          byte[] payload = new byte[length];
          is.readFully(payload);
          if (type == REPLY) {
            DecodedPayload dec =
                payload.length == 0 ? DecodedPayload.EMPTY : decodePayload(payload);
            CompletableFuture<ReplyFrame> f = waiting.remove(tx);
            if (f != null) {
              f.complete(new ReplyFrame(a, dec));
            } else {
              dec.discard();
            }
          } else {
            int handle = a, code = b, flags = c;
            DecodedPayload dec = decodePayload(payload);
            Runnable call = () -> serve(tx, handle, code, flags, dec);
            try {
              if ((flags & IBinder.FLAG_ONEWAY) != 0) {
                oneway.execute(call);
              } else {
                pool.execute(call);
              }
            } catch (RejectedExecutionException e) {
              dec.discard();
            }
          }
        }
      } catch (IOException | RuntimeException | OutOfMemoryError e) {
        close();
      }
    }

    private void serve(int tx, int handle, int code, int flags, DecodedPayload dec) {
      boolean oneWay = (flags & IBinder.FLAG_ONEWAY) != 0;
      IBinder b = exported.get(handle);
      int status;
      Parcel reply = null;
      if (b == null) {
        dec.discard();
        status = NO_HANDLE;
      } else {
        Parcel data = Parcel.obtain();
        reply = oneWay ? null : Parcel.obtain();
        try {
          dec.fill(data);
          Caller who = peer;
          org.robolectric.shadows.ShadowBinder.CallingIdentity before =
              who == null
                  ? null
                  : org.robolectric.shadows.ShadowBinder.setCallingIdentityForCurrentThread(
                      who.identity());
          try {
            status = b.transact(code, data, reply, flags) ? OK : FAILED;
          } finally {
            if (who != null) {
              org.robolectric.shadows.ShadowBinder.setCallingIdentityForCurrentThread(before);
            }
          }
        } catch (Throwable e) {
          dec.discard();
          System.err.println(
              "[apksim] binder call " + code + " to handle " + handle + " threw: " + e);
          status = EXCEPTION;
        } finally {
          data.recycle();
        }
      }
      if (oneWay) {
        if (reply != null) {
          reply.recycle();
        }
        return;
      }
      try {
        synchronized (os) {
          if (closed) {
            throw new IOException("closed");
          }
          byte[] answer = new byte[0];
          int finalStatus = status;
          if (reply != null && (status == OK || status == FAILED)) {
            boolean sentRights = false;
            try {
              EncodedPayload enc = encodePayload(reply, port);
              sentRights = enc.sentRights;
              answer = enc.bytes;
            } catch (Throwable e) {
              System.err.println(
                  "[apksim] binder reply " + code + " from handle " + handle + " threw: " + e);
              if (sentRights) {
                throw new IOException("partial descriptor transfer in reply", e);
              }
              finalStatus = EXCEPTION;
              answer = new byte[0];
            }
          }
          writeFrame(REPLY, tx, finalStatus, 0, 0, answer);
        }
      } catch (IOException e) {
        close();
      } finally {
        if (reply != null) {
          reply.recycle();
        }
      }
    }

    boolean call(int handle, int code, Parcel data, Parcel reply, int flags)
        throws RemoteException {
      boolean oneWay = (flags & IBinder.FLAG_ONEWAY) != 0;
      int tx = nextTx.getAndIncrement();
      CompletableFuture<ReplyFrame> f = oneWay ? null : new CompletableFuture<>();
      if (f != null) {
        waiting.put(tx, f);
      }
      boolean sentRights = false;
      try {
        synchronized (os) {
          if (closed) {
            throw new IOException("closed");
          }
          EncodedPayload enc = encodePayload(data, port);
          sentRights = enc.sentRights;
          writeFrame(TX, tx, handle, code, flags, enc.bytes);
        }
      } catch (RuntimeException e) {
        waiting.remove(tx);
        if (sentRights) {
          close();
        }
        throw e;
      } catch (IOException e) {
        waiting.remove(tx);
        close();
        throw new android.os.DeadObjectException("the app at binder port " + port + " is gone");
      }
      if (f == null) {
        return true;
      }
      ReplyFrame r;
      try {
        r = f.get();
      } catch (InterruptedException e) {
        CompletableFuture<ReplyFrame> removed = waiting.remove(tx);
        if (removed != null && removed.isDone()) {
          try {
            removed.get().payload().discard();
          } catch (Exception ignored) {
          }
        }
        Thread.currentThread().interrupt();
        throw new android.os.DeadObjectException("interrupted waiting for a binder reply");
      } catch (ExecutionException e) {
        throw new android.os.DeadObjectException("the app at binder port " + port + " is gone");
      }
      int status = r.status();
      if (status == NO_HANDLE) {
        r.payload().discard();
        throw new android.os.DeadObjectException("binder handle " + handle + " is gone");
      }
      if (status == EXCEPTION) {
        r.payload().discard();
        throw new RemoteException("the call " + code + " failed in the app at binder port " + port);
      }
      if (reply != null && r.payload() != DecodedPayload.EMPTY) {
        try {
          r.payload().fill(reply);
        } catch (RuntimeException e) {
          throw e;
        } catch (Exception e) {
          throw new IllegalStateException("cannot read a Parcel from another app: " + e, e);
        }
      } else {
        r.payload().discard();
      }
      return status == OK;
    }

    void close() {
      if (closed) {
        return;
      }
      closed = true;
      try {
        socket.close();
      } catch (IOException ignored) {
      }
      oneway.shutdown();
      for (CompletableFuture<ReplyFrame> f : waiting.values()) {
        f.completeExceptionally(new EOFException());
      }
      waiting.clear();
      if (port >= 0) {
        out.remove(port, this);
        died(port);
      }
    }
  }

  private static void died(int port) {
    List<Proxy> dead = new ArrayList<>();
    synchronized (proxies) {
      for (Proxy p : proxies.values()) {
        if (p.port == port) {
          dead.add(p);
        }
      }
      proxies.values().removeAll(dead);
    }
    for (Proxy p : dead) {
      p.die();
    }
  }

  record Caller(int uid, int pid, String pkg) {
    static final Caller SELF =
        new Caller(android.os.Process.myUid(), android.os.Process.myPid(), ownPackage());

    private static String ownPackage() {
      try {
        return org.robolectric.RuntimeEnvironment.getApplication().getPackageName();
      } catch (RuntimeException e) {
        String p = System.getProperty("apksim.package");
        return p == null ? "" : p;
      }
    }

    void write(DataOutputStream o) throws IOException {
      o.writeInt(uid);
      o.writeInt(pid);
      o.writeUTF(pkg);
    }

    static Caller read(DataInputStream in) throws IOException {
      Caller c = new Caller(in.readInt(), in.readInt(), in.readUTF());
      known(c);
      return c;
    }

    org.robolectric.shadows.ShadowBinder.CallingIdentity identity() {
      return org.robolectric.shadows.ShadowBinder.CallingIdentity.newBuilder()
          .setUid(uid)
          .setPid(pid)
          .setUserHandle(android.os.UserHandle.getUserHandleForUid(uid))
          .build();
    }
  }

  private static final Map<Integer, Caller> callers = new ConcurrentHashMap<>();

  static String packageOf(int uid) {
    Caller c = callers.get(uid);
    return c == null ? null : c.pkg();
  }

  private static void known(Caller c) {
    if (c.pkg().isEmpty()
        || c.uid() == android.os.Process.myUid()
        || callers.putIfAbsent(c.uid(), c) != null) {
      return;
    }
    try {
      var pm =
          org.robolectric.Shadows.shadowOf(
              org.robolectric.RuntimeEnvironment.getApplication().getPackageManager());
      pm.setPackagesForUid(c.uid(), c.pkg());
      pm.setNameForUid(c.uid(), c.pkg());
    } catch (RuntimeException e) {
    }
  }

  static final class Proxy implements IBinder {
    final int port, handle;
    final long key;
    private final List<DeathRecipient> recipients = new ArrayList<>();
    private volatile boolean dead;

    Proxy(int port, long key, int handle) {
      this.port = port;
      this.key = key;
      this.handle = handle;
    }

    @Override
    public boolean transact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
      if (dead) {
        throw new android.os.DeadObjectException();
      }
      try {
        return connect(port, key).call(handle, code, data, reply, flags);
      } catch (IOException e) {
        die();
        throw new android.os.DeadObjectException("the app at binder port " + port + " is gone");
      }
    }

    @Override
    public String getInterfaceDescriptor() throws RemoteException {
      Parcel data = Parcel.obtain(), reply = Parcel.obtain();
      try {
        transact(INTERFACE_TRANSACTION, data, reply, 0);
        return reply.readString();
      } finally {
        data.recycle();
        reply.recycle();
      }
    }

    @Override
    public boolean pingBinder() {
      if (dead) {
        return false;
      }
      try {
        connect(port, key);
        return true;
      } catch (IOException e) {
        return false;
      }
    }

    @Override
    public boolean isBinderAlive() {
      return !dead;
    }

    @Override
    public IInterface queryLocalInterface(String descriptor) {
      return null;
    }

    @Override
    public void dump(FileDescriptor fd, String[] args) {}

    @Override
    public void dumpAsync(FileDescriptor fd, String[] args) {}

    @Override
    public void shellCommand(
        FileDescriptor in,
        FileDescriptor out,
        FileDescriptor err,
        String[] args,
        android.os.ShellCallback callback,
        android.os.ResultReceiver result) {}

    @Override
    public void linkToDeath(DeathRecipient recipient, int flags) throws RemoteException {
      if (dead) {
        throw new android.os.DeadObjectException();
      }
      try {
        connect(port, key);
      } catch (IOException e) {
        throw new android.os.DeadObjectException();
      }
      synchronized (recipients) {
        recipients.add(recipient);
      }
      if (dead) {
        synchronized (recipients) {
          recipients.remove(recipient);
        }
        throw new android.os.DeadObjectException();
      }
    }

    @Override
    public boolean unlinkToDeath(DeathRecipient recipient, int flags) {
      synchronized (recipients) {
        return recipients.remove(recipient);
      }
    }

    void die() {
      if (dead) {
        return;
      }
      dead = true;
      List<DeathRecipient> told;
      synchronized (recipients) {
        told = new ArrayList<>(recipients);
        recipients.clear();
      }
      for (DeathRecipient r : told) {
        pool.execute(
            () -> {
              try {
                r.binderDied(this);
              } catch (Throwable e) {
                System.err.println("[apksim] binderDied threw: " + e);
              }
            });
      }
    }

    @Override
    public String toString() {
      return "BinderProxy{apksim port " + port + " handle " + handle + "}";
    }
  }

  private static final byte P_BINDER = 1, P_FILE = 2, P_FD = 3;

  static byte[] encode(Parcel p) {
    return encode(p, -1);
  }

  static byte[] encode(Parcel p, int target) {
    return encodePayload(p, target).bytes;
  }

  private static EncodedPayload encodePayload(Parcel p, int target) {
    boolean sentRights = false;
    ParcelBuffer buf = ShadowSimParcel.buffer(p);
    Map<Integer, ParcelBuffer.Sent> files = buf.files();
    try {
      ByteArrayOutputStream bytes = new ByteArrayOutputStream();
      DataOutputStream o = new DataOutputStream(bytes);
      byte[] raw = buf.bytes();
      o.writeInt(raw.length);
      o.write(raw);
      for (Map.Entry<Integer, Object> e : buf.objects().entrySet()) {
        if (!(e.getValue() instanceof IBinder b)) continue;
        o.writeByte(P_BINDER);
        o.writeInt(e.getKey());
        if (b instanceof Proxy proxy) {
          o.writeInt(proxy.port);
          o.writeLong(proxy.key);
          o.writeInt(proxy.handle);
        } else {
          o.writeInt(port());
          o.writeLong(KEY);
          o.writeInt(export(b));
        }
      }
      for (Map.Entry<Integer, ParcelBuffer.Sent> e : files.entrySet()) {
        RemoteFds.Ref file = e.getValue().file;
        if (file == null) continue;
        if (file.path() != null) {
          o.writeByte(P_FILE);
          o.writeInt(e.getKey());
          o.writeUTF(file.path());
          o.writeUTF(file.mode());
          o.writeLong(file.position());
        } else if (file != RemoteFds.UNREADABLE
            && (file == RemoteFds.NONE || Rights.hasChannel(target))) {
          int rawFd = RemoteFds.raw(file, e.getValue().id);
          int tag = Rights.send(target, rawFd);
          sentRights = true;
          o.writeByte(P_FD);
          o.writeInt(e.getKey());
          o.writeInt(tag);
        } else {
          throw new IllegalArgumentException(
              "a ParcelFileDescriptor of a deleted or closed file cannot go to another app");
        }
      }
      o.flush();
      return new EncodedPayload(bytes.toByteArray(), sentRights);
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new IllegalStateException("cannot send this Parcel to another app: " + e, e);
    } finally {
      for (ParcelBuffer.Sent sent : files.values()) {
        if (sent.file != null) RemoteFds.sent(sent.id);
      }
    }
  }

  static void mark(Parcel p, int at, RemoteFds.Ref ref) {
    ShadowSimParcel.buffer(p).mark(at, ref);
  }

  static void decode(byte[] bytes, Parcel p) {
    DecodedPayload dec = decodePayload(bytes);
    try {
      dec.fill(p);
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new IllegalStateException("cannot read a Parcel from another app: " + e, e);
    }
  }

  private static DecodedPayload decodePayload(byte[] bytes) {
    List<PlacedBinder> binders = new ArrayList<>();
    List<PlacedFile> files = new ArrayList<>();
    List<Integer> transitIds = new ArrayList<>();
    try {
      DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes));
      int size = in.readInt();
      if (size < 0 || size > in.available() || size > MAX_FRAME) {
        throw new IOException("a Parcel of " + size + " bytes in " + bytes.length);
      }
      byte[] raw = in.readNBytes(size);
      while (in.available() > 0) {
        byte kind = in.readByte();
        int at = in.readInt();
        switch (kind) {
          case P_BINDER -> binders.add(new PlacedBinder(at, get(in.readInt(), in.readLong(), in.readInt())));
          case P_FILE -> {
            int id = RemoteFds.open(in.readUTF(), in.readUTF(), in.readLong());
            transitIds.add(id);
            files.add(new PlacedFile(at, id));
          }
          case P_FD -> {
            int id = Rights.receive(in.readInt());
            transitIds.add(id);
            files.add(new PlacedFile(at, id));
          }
          default -> throw new IOException("unknown Parcel object " + kind);
        }
      }
      return new DecodedPayload(raw, binders, files, transitIds, null);
    } catch (Throwable e) {
      for (int id : transitIds) {
        RemoteFds.sent(id);
      }
      return new DecodedPayload(new byte[0], List.of(), List.of(), List.of(), e);
    }
  }
}
