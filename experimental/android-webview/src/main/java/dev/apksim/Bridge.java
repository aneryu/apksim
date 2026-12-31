package dev.apksim;

import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Binder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.RemoteException;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

public final class Bridge {
  private static final String TARGET_PKG = "com.android.webview";
  private static final String TARGET_CLS =
      "org.chromium.content.app.SandboxedProcessService1";
  private static final String EXPECTED_DESCRIPTOR =
      "org.chromium.base.process_launcher.IChildProcessService";
  static final ComponentName TARGET = new ComponentName(TARGET_PKG, TARGET_CLS);
  private static final Map<String, IBinder> peers = new LinkedHashMap<>();
  private static int nextSlot;
  private static boolean unboundAny;
  private static final Map<String, DynamicSlot> dynamicSlots = new LinkedHashMap<>();
  private static final Map<ServiceConnection, String> connInstances = new IdentityHashMap<>();
  private static final Map<String, Set<ServiceConnection>> instanceConns = new LinkedHashMap<>();
  private static final AtomicBoolean shutdownHookAdded = new AtomicBoolean();

  private record DynamicSlot(
      int slot,
      Process proc,
      int portKey,
      int sockFd,
      Path epFile,
      Path sockFile,
      Path logFile,
      String dataSlot) {}

  private Bridge() {}

  private static Path dir() {
    String p = System.getProperty("apksim.experimental.androidWebView.dir");
    if (p == null || p.isEmpty()) {
      throw new IllegalStateException("missing apksim.experimental.androidWebView.dir");
    }
    return Path.of(p);
  }

  static String parseSlot(String raw) {
    if (raw == null || raw.isEmpty()) {
      throw new IllegalArgumentException("missing apksim.experimental.androidWebView.slot");
    }
    for (int idx = 0; idx < raw.length(); idx++) {
      char c = raw.charAt(idx);
      if (c < '0' || c > '9') {
        throw new IllegalArgumentException("invalid apksim.experimental.androidWebView.slot");
      }
    }
    int val;
    try {
      val = Integer.parseInt(raw);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("invalid apksim.experimental.androidWebView.slot");
    }
    if (!Integer.toString(val).equals(raw)) {
      throw new IllegalArgumentException("invalid apksim.experimental.androidWebView.slot");
    }
    return raw;
  }

  private static boolean isTarget(ComponentName cn) {
    return cn != null
        && TARGET_PKG.equals(cn.getPackageName())
        && TARGET_CLS.equals(cn.getClassName());
  }

  private static boolean isLowerHex(String s) {
    if (s.isEmpty() || s.length() > 16) {
      return false;
    }
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f');
      if (!ok) {
        return false;
      }
    }
    return true;
  }

  private static boolean isAsciiDecimal(String s) {
    if (s.isEmpty() || (s.length() > 1 && s.charAt(0) == '0')) {
      return false;
    }
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < '0' || c > '9') {
        return false;
      }
    }
    return true;
  }

  static Endpoint parseEndpoint(String raw) {
    if (raw == null) {
      throw new IllegalArgumentException("null endpoint");
    }
    String trimmed = raw.strip();
    int space = trimmed.indexOf(' ');
    if (space <= 0 || space != trimmed.lastIndexOf(' ') || space == trimmed.length() - 1) {
      throw new IllegalArgumentException("malformed endpoint");
    }
    String address = trimmed.substring(0, space);
    String handleStr = trimmed.substring(space + 1);
    int colon = address.indexOf(':');
    if (colon <= 0 || colon != address.lastIndexOf(':') || colon == address.length() - 1) {
      throw new IllegalArgumentException("malformed endpoint");
    }
    String portStr = address.substring(0, colon);
    String tokenStr = address.substring(colon + 1);
    if (!isAsciiDecimal(portStr) || !isLowerHex(tokenStr) || !isAsciiDecimal(handleStr)) {
      throw new IllegalArgumentException("malformed endpoint");
    }
    int port;
    int handle;
    try {
      port = Integer.parseInt(portStr);
      handle = Integer.parseInt(handleStr);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("malformed endpoint");
    }
    if (port < 1 || port > 65535 || handle <= 0) {
      throw new IllegalArgumentException("endpoint out of range");
    }
    return new Endpoint(address, port, handle);
  }

  static final class Endpoint {
    final String address;
    final int port;
    final int handle;

    Endpoint(String address, int port, int handle) {
      this.address = address;
      this.port = port;
      this.handle = handle;
    }
  }

  public static void publish(Service svc) throws Exception {
    if (svc == null) {
      throw new IllegalArgumentException("null service");
    }
    String n = parseSlot(System.getProperty("apksim.experimental.androidWebView.slot"));
    Path d = dir();
    Path dst = d.resolve(n);
    if (Files.exists(dst)) {
      throw new IllegalStateException("endpoint slot already exists");
    }
    if (Integer.getInteger("apksim.experimental.androidWebView.pipe") == null) {
      String sock = System.getProperty("apksim.experimental.androidWebView.sock");
      if (sock != null && !sock.isEmpty()) {
        Rights.ensureLoaded();
        int fd = Rights.bindUnixDgram(sock);
        if (fd < 0) {
          throw new IOException("bindUnixDgram failed: " + fd);
        }
        Rights.setPipeFd(fd);
      }
    }
    Handler main = new Handler(Looper.getMainLooper());
    IBinder gate =
        new Binder() {
          IBinder bound;

          @Override
          protected boolean onTransact(int code, Parcel data, Parcel reply, int flags)
              throws RemoteException {
            if (code != 1 || data == null || reply == null) {
              return false;
            }
            Intent intent = Intent.CREATOR.createFromParcel(data);
            if (intent == null || !isTarget(intent.getComponent())) {
              return false;
            }
            FutureTask<IBinder> task =
                new FutureTask<>(
                    () -> {
                      if (bound == null) {
                        bound = svc.onBind(intent);
                      }
                      return bound;
                    });
            if (Looper.myLooper() == main.getLooper()) {
              task.run();
            } else if (!main.post(task)) {
              throw new RemoteException("main handler rejected bind");
            }
            try {
              IBinder b = task.get(4, TimeUnit.SECONDS);
              if (b == null) {
                throw new RemoteException("null binder from onBind");
              }
              reply.writeStrongBinder(b);
              return true;
            } catch (InterruptedException e) {
              task.cancel(false);
              Thread.currentThread().interrupt();
              throw new RemoteException("bind interrupted");
            } catch (TimeoutException | ExecutionException e) {
              task.cancel(false);
              throw new RemoteException("bind failed");
            }
          }
        };
    Path tmp = d.resolve(n + ".tmp");
    Files.writeString(
        tmp,
        RemoteBinders.endpoint() + " " + RemoteBinders.export(gate),
        StandardOpenOption.CREATE_NEW,
        StandardOpenOption.WRITE);
    try {
      Files.createLink(dst, tmp);
    } finally {
      Files.deleteIfExists(tmp);
    }
    System.err.println("CHILD ready " + n);
  }

  @FunctionalInterface
  interface RemoteConnector {
    IBinder connect(Endpoint ep) throws Exception;
  }

  private static void ensureShutdownHook() {
    if (shutdownHookAdded.compareAndSet(false, true)) {
      Runtime.getRuntime()
          .addShutdownHook(
              new Thread(
                  () -> {
                    List<DynamicSlot> all;
                    synchronized (peers) {
                      all = new ArrayList<>(dynamicSlots.values());
                      dynamicSlots.clear();
                    }
                    for (DynamicSlot ds : all) {
                      teardownDynamic(ds);
                    }
                  },
                  "apksim-webview-cleanup"));
    }
  }

  private static void teardownDynamic(DynamicSlot ds) {
    if (ds == null) {
      return;
    }
    if (ds.portKey() > 0 && ds.sockFd() >= 0) {
      Rights.channels.remove(ds.portKey(), ds.sockFd());
    }
    if (ds.sockFd() >= 0) {
      try {
        Rights.ensureLoaded();
        Rights.closeFd(ds.sockFd());
      } catch (Throwable ignored) {
      }
    }
    if (ds.proc() != null && ds.proc().isAlive()) {
      ds.proc().destroy();
      try {
        if (!ds.proc().waitFor(2, TimeUnit.SECONDS)) {
          ds.proc().destroyForcibly();
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        ds.proc().destroyForcibly();
      }
    }
    try {
      if (ds.epFile() != null) Files.deleteIfExists(ds.epFile());
      if (ds.sockFile() != null) Files.deleteIfExists(ds.sockFile());
    } catch (IOException ignored) {
    }
    String cacheRoot = System.getProperty("apksim.cacheRoot");
    if (cacheRoot != null && !cacheRoot.isEmpty() && ds.dataSlot() != null) {
      Path slotDir = Path.of(cacheRoot, "data", "dev.apksim.webviewrenderer", ds.dataSlot() + "-0");
      try {
        if (Files.isDirectory(slotDir)) {
          Storage.deleteTree(slotDir);
        }
      } catch (Throwable ignored) {
      }
    }
  }

  private static DynamicSlot spawnRenderer(int slot, String rendererApk, Path d) throws Exception {
    String root = System.getProperty("apksim.root");
    if (root == null || root.isEmpty()) {
      return null;
    }
    Path launcher = Path.of(root, "apksim");
    if (!Files.isRegularFile(launcher)) {
      return null;
    }
    Path epFile = d.resolve(Integer.toString(slot));
    Path sockFile = d.resolve("r" + slot + ".sock");
    if (sockFile.toString().length() >= 100) {
      sockFile = Path.of(System.getProperty("java.io.tmpdir"), "wv-" + ProcessHandle.current().pid() + "-" + slot + ".sock");
    }
    Path logFile = d.resolve("renderer-" + slot + ".log");
    Files.deleteIfExists(epFile);
    Files.deleteIfExists(sockFile);
    String dataSlot = "wxwv" + ProcessHandle.current().pid() + "s" + slot;

    List<String> cmd = new ArrayList<>();
    cmd.add(launcher.toString());
    cmd.add("--headless");
    cmd.add("--no-autofill");
    cmd.add("--control");
    cmd.add("auto");
    String device = System.getProperty("apksim.device");
    if (device != null && !device.isEmpty()) {
      cmd.add("--device");
      cmd.add(device);
    }
    cmd.add("--build");
    cmd.add("TYPE=userdebug");
    cmd.add("--data-slots");
    cmd.add(dataSlot);
    for (String key : new String[] {"path", "lib", "helper", "dir", "rights", "command"}) {
      String val = System.getProperty("apksim.experimental.androidWebView." + key);
      if (val != null && !val.isEmpty()) {
        cmd.add("--jvm");
        cmd.add("-Dapksim.experimental.androidWebView." + key + "=" + val);
      }
    }
    cmd.add("--jvm");
    cmd.add("-Dapksim.experimental.androidWebView.slot=" + slot);
    cmd.add("--jvm");
    cmd.add("-Dapksim.experimental.androidWebView.sock=" + sockFile);
    cmd.add(rendererApk);

    ProcessBuilder pb = new ProcessBuilder(cmd);
    pb.directory(new File(root));
    pb.redirectErrorStream(true);
    pb.redirectOutput(logFile.toFile());
    Map<String, String> env = pb.environment();
    env.remove("APKSIM_ELF_FALLBACK_FILE");
    env.remove("JAVA_TOOL_OPTIONS");
    env.remove("LD_PRELOAD");
    env.remove("DYLD_INSERT_LIBRARIES");
    env.put("APKSIM_STANDBY", "0");
    env.put("APKSIM_NO_PIN", "1");
    String owner = env.get("APKSIM_OWNER");
    env.put("APKSIM_OWNER", (owner != null && !owner.isEmpty()) ? owner + "-webview" : "apksim-webview");

    Process proc = pb.start();
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
    while (!Files.isRegularFile(epFile)) {
      if (!proc.isAlive()) {
        System.err.println("[apksim] dynamic WebView renderer " + slot + " exited early (" + proc.exitValue() + "), see " + logFile);
        return null;
      }
      if (System.nanoTime() >= deadline) {
        System.err.println("[apksim] timed out waiting for dynamic WebView renderer " + slot + ", see " + logFile);
        proc.destroyForcibly();
        return null;
      }
      Thread.sleep(50);
    }
    Rights.ensureLoaded();
    int sockFd = Rights.connectUnixDgram(sockFile.toString());
    if (sockFd < 0) {
      System.err.println("[apksim] connectUnixDgram failed for WebView renderer " + slot + ": " + sockFd);
      proc.destroyForcibly();
      Files.deleteIfExists(epFile);
      Files.deleteIfExists(sockFile);
      return null;
    }
    return new DynamicSlot(slot, proc, -1, sockFd, epFile, sockFile, logFile, dataSlot);
  }

  static IBinder resolvePeer(
      String instance,
      ConcurrentMap<Integer, Integer> channelMap,
      RemoteConnector connector) {
    synchronized (peers) {
      IBinder ref = peers.get(instance);
      if (ref != null) {
        return ref;
      }
      int slot = (peers.isEmpty() && !unboundAny) ? 0 : Math.max(peers.size(), nextSlot);
      Integer pipe = Integer.getInteger("apksim.experimental.androidWebView.pipe" + slot);
      DynamicSlot spawned = null;
      if (pipe == null) {
        String rendererApk = System.getProperty("apksim.experimental.androidWebView.renderer");
        if (rendererApk == null || rendererApk.isEmpty()) {
          return null;
        }
        try {
          spawned = spawnRenderer(slot, rendererApk, dir());
        } catch (Exception e) {
          System.err.println("[apksim] failed to spawn dynamic WebView renderer " + slot + ": " + e);
          return null;
        }
        if (spawned == null) {
          return null;
        }
        pipe = spawned.sockFd();
      } else if (pipe < 0) {
        return null;
      }
      ConcurrentMap<Integer, Integer> ch = channelMap;
      Integer portKey = null;
      boolean registered = false;
      boolean ok = false;
      try {
        String raw = Files.readString(dir().resolve(Integer.toString(slot)));
        Endpoint parsed = parseEndpoint(raw);
        portKey = parsed.port;
        if (ch == null) {
          ch = Rights.channels;
        }
        Integer existing = ch.putIfAbsent(portKey, pipe);
        if (existing != null) {
          if (!existing.equals(pipe)) {
            return null;
          }
        } else {
          registered = true;
        }
        IBinder b = connector.connect(parsed);
        if (b == null || !EXPECTED_DESCRIPTOR.equals(b.getInterfaceDescriptor())) {
          return null;
        }
        peers.put(instance, b);
        nextSlot = slot + 1;
        if (spawned != null) {
          ensureShutdownHook();
          dynamicSlots.put(
              instance,
              new DynamicSlot(
                  spawned.slot(),
                  spawned.proc(),
                  portKey,
                  spawned.sockFd(),
                  spawned.epFile(),
                  spawned.sockFile(),
                  spawned.logFile(),
                  spawned.dataSlot()));
        }
        ok = true;
        System.err.println("PARENT remote endpoint " + slot + (spawned != null ? " (dynamic)" : ""));
        return b;
      } catch (Exception e) {
        return null;
      } finally {
        if (!ok) {
          if (registered && ch != null && portKey != null) {
            ch.remove(portKey, pipe);
          }
          if (spawned != null) {
            teardownDynamic(spawned);
          }
        }
      }
    }
  }

  public static boolean bindIsolatedService(
      Intent i, int flags, String instance, Executor executor, ServiceConnection conn) {
    if (i == null || executor == null || conn == null) {
      return false;
    }
    if (!isTarget(i.getComponent())
        || instance == null
        || (flags & Context.BIND_EXTERNAL_SERVICE) == 0) {
      return false;
    }
    IBinder ref =
        resolvePeer(
            instance,
            null,
            parsed -> {
              IBinder gate = RemoteBinders.get(parsed.address, parsed.handle);
              if (gate == null) {
                return null;
              }
              Parcel data = Parcel.obtain();
              Parcel reply = Parcel.obtain();
              try {
                i.writeToParcel(data, 0);
                if (!gate.transact(1, data, reply, 0)) {
                  return null;
                }
                return reply.readStrongBinder();
              } finally {
                data.recycle();
                reply.recycle();
              }
            });
    if (ref == null) {
      return false;
    }
    synchronized (peers) {
      connInstances.put(conn, instance);
      instanceConns
          .computeIfAbsent(instance, k -> Collections.newSetFromMap(new IdentityHashMap<>()))
          .add(conn);
    }
    executor.execute(() -> conn.onServiceConnected(TARGET, ref));
    return true;
  }

  public static void unbindIsolatedService(ServiceConnection conn) {
    if (conn == null) {
      return;
    }
    DynamicSlot toClose = null;
    synchronized (peers) {
      String instance = connInstances.remove(conn);
      if (instance == null) {
        return;
      }
      Set<ServiceConnection> set = instanceConns.get(instance);
      if (set != null) {
        set.remove(conn);
        if (set.isEmpty()) {
          instanceConns.remove(instance);
          peers.remove(instance);
          unboundAny = true;
          toClose = dynamicSlots.remove(instance);
        }
      }
    }
    if (toClose != null) {
      DynamicSlot ds = toClose;
      Thread t = new Thread(() -> teardownDynamic(ds), "apksim-webview-reap-" + ds.slot());
      t.setDaemon(true);
      t.start();
    }
  }
}
