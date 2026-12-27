package dev.apksim;

import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowParcelFileDescriptor;

/**
 * ParcelFileDescriptors across processes for the offline Android WebView experiment.
 *
 * <p>Regular files that still exist on disk cross by path, mode and offset; bare descriptors
 * (pipes, sockets, adopted native handles) and unlinked-while-open files (such as file-backed
 * shared memory regions) cross over {@link Rights} ({@code SCM_RIGHTS}) when a descriptor channel
 * is registered for the target Binder endpoint.
 */
final class RemoteFds {
  record Ref(
      String path,
      String mode,
      long position,
      boolean transitOwned,
      WeakReference<RandomAccessFile> liveFile) {
    Ref withTransitOwned(boolean owned) {
      return transitOwned == owned
          ? this
          : new Ref(path, mode, position, owned, liveFile);
    }
  }

  /** Closed or unreadable descriptor: refused when sent to another process. */
  static final Ref UNREADABLE = new Ref(null, null, 0, false, null);

  /** Bare descriptor with no RandomAccessFile path in Robolectric. */
  static final Ref NONE = new Ref(null, null, 0, true, null);

  private static final Map<Object, Ref> marked = Collections.synchronizedMap(new WeakHashMap<>());
  private static final Map<RandomAccessFile, Ref> opened =
      Collections.synchronizedMap(new WeakHashMap<>());
  private static final Set<Integer> sentAway = ConcurrentHashMap.newKeySet();

  private static Field file;
  private static Field origFile;
  private static Field origMode;
  private static Field lazyFileId;
  private static Field transit;
  private static Field nextFileId;
  private static Field fdNumber;
  private static Field pledged;
  private static Field closed;
  private static Field listener;
  private static Field handler;

  private RemoteFds() {}

  private static synchronized void reflect() throws ReflectiveOperationException {
    if (fdNumber != null) {
      return;
    }
    Class<?> s = ShadowParcelFileDescriptor.class;
    file = field(s, "file");
    origFile = field(s, "origFile");
    origMode = field(s, "origMode");
    lazyFileId = field(s, "lazyFileId");
    transit = field(s, "filesInTransitById");
    nextFileId = field(s, "NEXT_FILE_ID");
    pledged = field(s, "fileIdPledgedOnClose");
    closed = field(s, "closed");
    listener = field(s, "onCloseListener");
    handler = field(s, "handler");
    fdNumber = field(FileDescriptor.class, "fd");
  }

  private static Field field(Class<?> c, String name) throws NoSuchFieldException {
    Field f = c.getDeclaredField(name);
    f.setAccessible(true);
    return f;
  }

  @SuppressWarnings("unchecked")
  private static Map<Integer, RandomAccessFile> transit() throws ReflectiveOperationException {
    reflect();
    return (Map<Integer, RandomAccessFile>) transit.get(null);
  }

  @Implements(ParcelFileDescriptor.class)
  public static class ShadowSharedParcelFileDescriptor
      extends LocalSockets.ShadowSimParcelFileDescriptor {
    @Implementation
    @Override
    protected void writeToParcel(Parcel out, int flags) {
      int at = out.dataPosition();
      Ref ref;
      try {
        ref = describe(this);
      } catch (Throwable e) {
        ref = UNREADABLE;
      }
      super.writeToParcel(out, flags);
      if (ref != null) {
        if (inParcel(this)) {
          ref = ref.withTransitOwned(false);
        }
        RemoteBinders.mark(out, at, ref);
      }
    }

    @Implementation
    @Override
    protected void close() throws IOException {
      try {
        reflect();
        int id = pledged.getInt(this);
        if (id != 0 && sentAway.remove(id)) {
          pledged.setInt(this, 0);
        }
      } catch (ReflectiveOperationException ignored) {
      }
      closeUnread(this);
      super.close();
    }
  }

  private static Ref describe(ShadowParcelFileDescriptor s)
      throws ReflectiveOperationException, IOException {
    reflect();
    if (closed.getBoolean(s)) {
      return UNREADABLE;
    }
    RandomAccessFile f = (RandomAccessFile) file.get(s);
    if (f == null) {
      int lazy = lazyFileId.getInt(s);
      if (lazy != 0) {
        f = transit().get(lazy);
      }
    }
    if (f == null) {
      return fromDescriptor(s) ? NONE : null;
    }
    if (Descriptors.number(f.getFD()) < 0) {
      return UNREADABLE;
    }
    if (ShadowSimSharedMemory.seals(f.getFD()) >= 0) {
      return new Ref(null, null, 0, true, new WeakReference<>(f));
    }
    File orig = (File) origFile.get(s);
    Ref from = opened.get(f);
    if (orig == null && from != null && from.path() != null && Files.exists(Path.of(from.path()))) {
      return new Ref(from.path(), from.mode(), f.getFilePointer(), true, null);
    }
    String path;
    try {
      path = orig != null ? orig.getAbsolutePath() : pathOf(f.getFD());
    } catch (IOException e) {
      return new Ref(null, null, 0, true, new WeakReference<>(f));
    }
    if (path == null || !Files.exists(Path.of(path))) {
      return new Ref(null, null, 0, true, new WeakReference<>(f));
    }
    String mode;
    if (orig != null) {
      int m = origMode.getInt(s);
      mode =
          (m & ParcelFileDescriptor.MODE_CREATE) == 0
                  && (m & ParcelFileDescriptor.MODE_READ_WRITE)
                      == ParcelFileDescriptor.MODE_READ_ONLY
              ? "r"
              : "rw";
    } else {
      mode = Files.isWritable(Path.of(path)) ? "rw" : "r";
    }
    return new Ref(path, mode, f.getFilePointer(), true, null);
  }

  static boolean closed(ShadowParcelFileDescriptor s) {
    try {
      reflect();
      return closed.getBoolean(s);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  static boolean hasFile(ShadowParcelFileDescriptor s) {
    try {
      reflect();
      return file.get(s) != null;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  static boolean fromDescriptor(ShadowParcelFileDescriptor s) {
    try {
      return !hasFile(s) && !closed(s) && lazyFileId.getInt(s) == 0;
    } catch (IllegalAccessException e) {
      throw new IllegalStateException(e);
    }
  }

  static boolean inParcel(ShadowParcelFileDescriptor s) {
    try {
      reflect();
      return pledged.getInt(s) != 0 && file.get(s) != null;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  static int raw(int id) throws IOException, ReflectiveOperationException {
    return raw(null, id);
  }

  static int raw(Ref ref, int id) throws IOException, ReflectiveOperationException {
    RandomAccessFile f = transit().get(id);
    if (f == null && ref != null && ref.liveFile() != null) {
      f = ref.liveFile().get();
    }
    if (f == null) {
      throw new IOException("missing transit file");
    }
    int fd = Descriptors.number(f.getFD());
    if (fd < 0) {
      throw new IOException("closed transit descriptor");
    }
    return fd;
  }

  static int send(FileDescriptor fd, int last) throws IOException {
    try {
      reflect();
      if (last != 0 && transit().containsKey(last)) {
        return last;
      }
      RandomAccessFile copy = Descriptors.dupAsFile(fd);
      return putTransit(copy);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  static int send(ShadowParcelFileDescriptor s, FileDescriptor fd, int last) throws IOException {
    try {
      reflect();
      if (last != 0 && transit().containsKey(last)) {
        return last;
      }
      RandomAccessFile copy = copy(s == null ? null : (RandomAccessFile) file.get(s), fd);
      return putTransit(copy);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private static int putTransit(RandomAccessFile copy) throws ReflectiveOperationException {
    boolean queued = false;
    try {
      int id = ((AtomicInteger) nextFileId.get(null)).incrementAndGet();
      RandomAccessFile prev = transit().put(id, copy);
      queued = true;
      if (prev != null && prev != copy) {
        try {
          prev.close();
        } catch (IOException ignored) {
        }
      }
      return id;
    } finally {
      if (!queued) {
        try {
          copy.close();
        } catch (IOException ignored) {
        }
      }
    }
  }

  private static RandomAccessFile copy(RandomAccessFile f, FileDescriptor fd) throws IOException {
    RandomAccessFile copy = Descriptors.dupAsFile(fd);
    Ref from = f == null ? null : opened.get(f);
    if (from != null) {
      opened.put(copy, from);
    }
    return copy;
  }

  static void closeUnread(ShadowParcelFileDescriptor s) throws IOException {
    try {
      reflect();
      int id = lazyFileId.getInt(s);
      if (id == 0 || file.get(s) != null) {
        return;
      }
      lazyFileId.setInt(s, 0);
      RandomAccessFile f = transit().remove(id);
      if (f != null) {
        f.close();
      }
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  static ParcelFileDescriptor[] pipe() throws IOException {
    try {
      FileDescriptor[] ends = OsFiles.pipe2(android.system.OsConstants.O_CLOEXEC);
      return new ParcelFileDescriptor[] {
        new ParcelFileDescriptor(ends[0]), new ParcelFileDescriptor(ends[1])
      };
    } catch (android.system.ErrnoException e) {
      throw e.rethrowAsIOException();
    }
  }

  static ParcelFileDescriptor dup(ShadowParcelFileDescriptor s) throws IOException {
    try {
      reflect();
      RandomAccessFile f = (RandomAccessFile) file.get(s);
      RandomAccessFile copy = copy(f, f.getFD());
      ParcelFileDescriptor out = new ParcelFileDescriptor(new FileDescriptor());
      ShadowParcelFileDescriptor o = org.robolectric.shadow.api.Shadow.extract(out);
      file.set(o, copy);
      origFile.set(o, origFile.get(s));
      origMode.setInt(o, origMode.getInt(s));
      return out;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  static void tell(
      ShadowParcelFileDescriptor s,
      android.os.Handler h,
      ParcelFileDescriptor.OnCloseListener l) {
    try {
      reflect();
      handler.set(s, h);
      listener.set(s, l);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  static void closesWith(ShadowParcelFileDescriptor s, IOException error) {
    try {
      reflect();
      ParcelFileDescriptor.OnCloseListener l =
          (ParcelFileDescriptor.OnCloseListener) listener.get(s);
      if (l != null) {
        listener.set(s, (ParcelFileDescriptor.OnCloseListener) none -> l.onClose(error));
      }
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  static Ref marked(Object item) {
    return marked.get(item);
  }

  static void mark(Object item, Ref ref) {
    marked.put(item, ref);
  }

  static void sent(Ref ref, Object value) {
    if (!(value instanceof Integer id)) {
      return;
    }
    if (ref != null && !ref.transitOwned()) {
      sentAway.add(id);
      return;
    }
    discardOne(id);
  }

  static void discardTransit(List<Integer> ids) {
    if (ids == null || ids.isEmpty()) {
      return;
    }
    for (Integer id : ids) {
      if (id != null) {
        discardOne(id);
      }
    }
  }

  private static void discardOne(int id) {
    try {
      RandomAccessFile f = transit().remove(id);
      if (f != null) {
        f.close();
      }
    } catch (ReflectiveOperationException | IOException ignored) {
    }
  }

  static int open(String path, String mode, long position) throws IOException {
    if (!Files.exists(Path.of(path))) {
      throw new IOException("the file another app passed is gone: " + path);
    }
    RandomAccessFile f = new RandomAccessFile(path, mode);
    try {
      f.seek(position);
      reflect();
      opened.put(f, new Ref(path, mode, 0, true, null));
      return putTransit(f);
    } catch (ReflectiveOperationException | IOException | RuntimeException e) {
      f.close();
      throw e instanceof IOException io ? io : new IOException(e);
    }
  }

  private static MethodHandle fcntl;

  static String pathOf(FileDescriptor fd) throws IOException, ReflectiveOperationException {
    reflect();
    int n = fdNumber.getInt(fd);
    if (n < 0) {
      throw new IOException("a closed descriptor");
    }
    if (!HostOs.MAC) {
      String p = Files.readSymbolicLink(Path.of("/proc/self/fd/" + n)).toString();
      if (p.endsWith(" (deleted)") || !p.startsWith("/")) {
        throw new IOException("not a file another app can open: " + p);
      }
      return p;
    }
    synchronized (RemoteFds.class) {
      if (fcntl == null) {
        Linker l = Linker.nativeLinker();
        fcntl =
            l.downcallHandle(
                l.defaultLookup().find("fcntl").orElseThrow(),
                FunctionDescriptor.of(
                    ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_INT,
                    ValueLayout.ADDRESS),
                Linker.Option.firstVariadicArg(2));
      }
    }
    try (Arena a = Arena.ofConfined()) {
      MemorySegment buf = a.allocate(1024);
      int r = (int) fcntl.invokeExact(n, 50 /* F_GETPATH */, buf);
      if (r == -1) {
        throw new IOException("fcntl(F_GETPATH) failed for descriptor " + n);
      }
      return buf.getString(0);
    } catch (IOException e) {
      throw e;
    } catch (Throwable e) {
      throw new IOException(e);
    }
  }
}
