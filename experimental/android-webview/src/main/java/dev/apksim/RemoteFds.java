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
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowParcelFileDescriptor;

/**
 * ParcelFileDescriptors across processes for the experimental Chromium Android WebView provider,
 * built on {@link ShadowSimParcel} / {@link ParcelBuffer} so it stays binary-compatible with
 * {@code --processes declared} and {@link LocalSockets}.
 *
 * <p>Regular files on disk cross by path, mode and offset; bare descriptors (pipes, sockets,
 * adopted native handles) and unlinked/sealed files (such as ashmem shared memory) cross over
 * {@link Rights} ({@code SCM_RIGHTS}) when a descriptor channel is registered for the target
 * Binder endpoint.
 */
final class RemoteFds {
  record Ref(
      String path,
      String mode,
      long position,
      WeakReference<RandomAccessFile> liveFile) {}

  /** Closed or unreadable descriptor: refused when sent to another process. */
  static final Ref UNREADABLE = new Ref(null, null, 0, null);

  /** Bare descriptor with no RandomAccessFile path in Robolectric. */
  static final Ref NONE = new Ref(null, null, 0, null);

  private static final Map<RandomAccessFile, Ref> opened =
      Collections.synchronizedMap(new WeakHashMap<>());

  private static Field file;
  private static Field origFile;
  private static Field origMode;
  private static Field transit;
  private static Field nextFileId;
  private static Field fdNumber;
  private static Field closed;
  private static Field listener;
  private static Field handler;

  private RemoteFds() {}

  private static synchronized void reflect() throws ReflectiveOperationException {
    if (fdNumber != null) return;
    Class<?> s = ShadowParcelFileDescriptor.class;
    file = field(s, "file");
    origFile = field(s, "origFile");
    origMode = field(s, "origMode");
    transit = field(s, "filesInTransitById");
    nextFileId = field(s, "NEXT_FILE_ID");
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
      if (ref != null) ShadowSimParcel.buffer(out).mark(at, ref);
    }
  }

  private static Ref describe(ShadowParcelFileDescriptor s)
      throws ReflectiveOperationException, IOException {
    reflect();
    if (closed.getBoolean(s)) return UNREADABLE;
    RandomAccessFile f = (RandomAccessFile) file.get(s);
    if (f == null) return fromDescriptor(s) ? NONE : null;
    if (Descriptors.number(f.getFD()) < 0) return UNREADABLE;
    if (ShadowSimSharedMemory.seals(f.getFD()) >= 0) {
      return new Ref(null, null, 0, new WeakReference<>(f));
    }
    File orig = (File) origFile.get(s);
    Ref from = opened.get(f);
    if (orig == null && from != null && from.path() != null && Files.exists(Path.of(from.path()))) {
      return new Ref(from.path(), from.mode(), f.getFilePointer(), null);
    }
    String path;
    try {
      path = orig != null ? orig.getAbsolutePath() : pathOf(f.getFD());
    } catch (IOException e) {
      return new Ref(null, null, 0, new WeakReference<>(f));
    }
    if (path == null || !Files.exists(Path.of(path))) {
      return new Ref(null, null, 0, new WeakReference<>(f));
    }
    String mode;
    if (orig != null) {
      int m = origMode.getInt(s);
      mode = (m & ParcelFileDescriptor.MODE_CREATE) == 0
          && (m & ParcelFileDescriptor.MODE_READ_WRITE) == ParcelFileDescriptor.MODE_READ_ONLY
          ? "r" : "rw";
    } else {
      mode = Files.isWritable(Path.of(path)) ? "rw" : "r";
    }
    return new Ref(path, mode, f.getFilePointer(), null);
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
    return !hasFile(s) && !closed(s);
  }

  static int raw(Ref ref, int id) throws IOException, ReflectiveOperationException {
    RandomAccessFile f = transit().get(id);
    if (f == null && ref != null && ref.liveFile() != null) {
      f = ref.liveFile().get();
    }
    if (f == null) throw new IOException("missing transit file");
    int fd = Descriptors.number(f.getFD());
    if (fd < 0) throw new IOException("closed transit descriptor");
    return fd;
  }

  static int send(ShadowParcelFileDescriptor s, FileDescriptor fd) throws IOException {
    try {
      reflect();
      RandomAccessFile copy = copy((RandomAccessFile) file.get(s), fd);
      int id = ((AtomicInteger) nextFileId.get(null)).incrementAndGet();
      transit().put(id, copy);
      return id;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  static int send(FileDescriptor fd, int last) throws IOException {
    try {
      reflect();
      if (last != 0 && transit().containsKey(last)) return last;
      RandomAccessFile copy = Descriptors.dupAsFile(fd);
      int id = ((AtomicInteger) nextFileId.get(null)).incrementAndGet();
      transit().put(id, copy);
      return id;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private static RandomAccessFile copy(RandomAccessFile f, FileDescriptor fd) throws IOException {
    RandomAccessFile copy = Descriptors.dupAsFile(fd);
    Ref from = f == null ? null : opened.get(f);
    if (from != null) opened.put(copy, from);
    return copy;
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

  static void sent(int id) {
    try {
      RandomAccessFile f = transit().remove(id);
      if (f != null) f.close();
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
      int id = ((AtomicInteger) nextFileId.get(null)).incrementAndGet();
      opened.put(f, new Ref(path, mode, 0, null));
      transit().put(id, f);
      return id;
    } catch (ReflectiveOperationException | IOException | RuntimeException e) {
      f.close();
      throw e instanceof IOException io ? io : new IOException(e);
    }
  }

  private static MethodHandle fcntl;

  static String pathOf(FileDescriptor fd) throws IOException, ReflectiveOperationException {
    reflect();
    int n = fdNumber.getInt(fd);
    if (n < 0) throw new IOException("a closed descriptor");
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
        fcntl = l.downcallHandle(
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
      if (r == -1) throw new IOException("fcntl(F_GETPATH) failed for descriptor " + n);
      return buf.getString(0);
    } catch (IOException e) {
      throw e;
    } catch (Throwable e) {
      throw new IOException(e);
    }
  }
}
